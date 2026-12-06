package com.poolpredictor2

import kotlin.math.abs
import kotlin.math.sign

/**
 * Kontrol loop-tertutup untuk memutar bidikan lewat swipe di meja.
 *
 * Respons game (derajat per px, arah, dan sumbu swipe mana yang memutar bidikan) tidak diketahui, jadi
 * dipelajari saat jalan: swipe percobaan, ukur perubahan sudut bidik, hitung gain, lalu koreksi
 * berulang sampai error kecil. Kalau dua sumbu sama-sama tidak mengubah sudut, menyerah.
 *
 * Tidak menyentuh Android; hanya dipanggil dari thread capture.
 */
class AimController {

    enum class Axis { HORIZONTAL, VERTICAL }

    /** px bertanda searah sumbu layar (kanan / bawah positif). */
    data class Move(val axis: Axis, val px: Float)

    var axis: Axis = Axis.HORIZONTAL
        private set
    var gaveUp: Boolean = false
        private set

    /** Derajat per px bertanda; NaN = belum dipelajari. */
    var gain: Float = Float.NaN
        private set

    private var attempts = 0
    private var failedAxes = 0

    /** Mulai bidikan baru: hitung ulang percobaan, tetap ingat gain yang sudah dipelajari. */
    fun startNewAim() {
        attempts = 0
        failedAxes = 0
        gaveUp = false
    }

    /** Hapus semua yang dipelajari (misal setelah ganti sensitivitas di game). */
    fun forget() {
        gain = Float.NaN
        axis = Axis.HORIZONTAL
        attempts = 0
        failedAxes = 0
        gaveUp = false
    }

    val attemptsUsed: Int get() = attempts

    /** Swipe berikutnya untuk memperkecil error (derajat, bertanda), atau null kalau menyerah. */
    fun nextMove(errorDeg: Float): Move? {
        if (gaveUp) return null
        if (attempts >= MAX_ATTEMPTS) {
            gaveUp = true
            return null
        }
        attempts++
        val px = if (gain.isNaN()) {
            PROBE_PX
        } else {
            val raw = (errorDeg / gain).coerceIn(-MAX_PX, MAX_PX)
            if (abs(raw) < MIN_PX) MIN_PX * (if (raw == 0f) 1f else sign(raw)) else raw
        }
        return Move(axis, px)
    }

    /** Laporkan hasil swipe: perubahan sudut bidik (derajat, bertanda) setelah swipe selesai dan settle. */
    fun onResult(move: Move, deltaDeg: Float) {
        if (abs(move.px) < 1f) return
        val measured = deltaDeg / move.px
        if (gain.isNaN()) {
            if (abs(deltaDeg) < NO_EFFECT_DEG) {
                failedAxes++
                if (failedAxes >= 2) gaveUp = true else axis = if (axis == Axis.HORIZONTAL) Axis.VERTICAL else Axis.HORIZONTAL
            } else {
                gain = measured
            }
        } else if (abs(deltaDeg) >= SMALL_DELTA_DEG) {
            val ratio = measured / gain
            gain = if (ratio in 0.3f..3f) 0.6f * gain + 0.4f * measured else measured
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 16
        const val PROBE_PX = 50f
        const val MAX_PX = 400f
        const val MIN_PX = 4f
        const val NO_EFFECT_DEG = 0.15f     // perubahan lebih kecil dari ini = swipe tidak berpengaruh
        const val SMALL_DELTA_DEG = 0.4f    // perubahan sekecil ini tidak dipakai memperbarui gain
    }
}
