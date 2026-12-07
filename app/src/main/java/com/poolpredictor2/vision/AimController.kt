package com.poolpredictor2

import kotlin.math.abs
import kotlin.math.sign

/**
 * Kontrol loop-tertutup untuk memutar bidikan lewat swipe di meja.
 *
 * Model: di 8 Ball Pool bidikan berputar mengikuti jari yang bergerak MELINGKARI bola putih, dan makin
 * jauh jari dari bola putih makin halus putarannya (perubahan sudut ~ gerak tegak lurus / jarak).
 * Karena itu swipe dibuat singgung (tangensial) pada jarak tertentu dari bola putih, dan gain dihitung
 * ternormalisasi: derajat per radian sudut jari (= derajat per (px / jarak)). Gain sebesar ~57 berarti
 * bidikan mengikuti jari 1:1. Gain tidak lagi bergantung pada titik awal swipe, yang dulu membuat
 * geseran kadang pelan dan kadang kencang.
 *
 * Gain dipelajari saat jalan: swipe percobaan kecil, ukur perubahan sudut, lalu koreksi bertahap dengan
 * redaman dan batas langkah (kecil dulu, dibesarkan setelah gain terbukti konsisten).
 *
 * Tidak menyentuh Android; hanya dipanggil dari thread capture.
 */
class AimController {

    /** px bertanda sepanjang garis singgung (positif = menambah sudut layar), pada jarak [radiusPx] dari bola putih. */
    data class Move(val px: Float, val radiusPx: Float)

    var gaveUp: Boolean = false
        private set

    /** Derajat per radian jari, bertanda; NaN = belum dipelajari. */
    var gain: Float = Float.NaN
        private set

    private var attempts = 0
    private var failedProbes = 0
    private var consistent = 0

    /** Mulai bidikan baru: hitung ulang percobaan, tetap ingat gain yang sudah dipelajari. */
    fun startNewAim() {
        attempts = 0
        failedProbes = 0
        gaveUp = false
    }

    /** Hapus semua yang dipelajari (misal setelah ganti sensitivitas di game). */
    fun forget() {
        gain = Float.NaN
        attempts = 0
        failedProbes = 0
        consistent = 0
        gaveUp = false
    }

    val attemptsUsed: Int get() = attempts

    /** Kembalikan satu percobaan (swipe ditolak sistem sehingga tidak benar-benar terjadi). */
    fun refundAttempt() {
        if (attempts > 0) attempts--
    }

    /** Swipe berikutnya untuk memperkecil error (derajat, bertanda), atau null kalau menyerah. */
    fun nextMove(errorDeg: Float, radiusPx: Float): Move? {
        if (gaveUp || radiusPx < 1f) return null
        if (attempts >= MAX_ATTEMPTS) {
            gaveUp = true
            return null
        }
        attempts++
        val fingerRad = if (gain.isNaN()) {
            PROBE_RAD
        } else {
            val cap = if (consistent >= 2) STEP_CAP_CONFIRMED_DEG else STEP_CAP_DEG
            val wantDeg = (errorDeg * DAMPING).coerceIn(-cap, cap)
            wantDeg / gain
        }
        var px = fingerRad * radiusPx
        if (abs(px) < MIN_PX) px = MIN_PX * (if (px >= 0f) 1f else -1f)
        return Move(px, radiusPx)
    }

    /** Laporkan hasil swipe: perubahan sudut bidik (derajat, bertanda) setelah swipe selesai dan settle. */
    fun onResult(move: Move, deltaDeg: Float) {
        if (abs(move.px) < 1f || move.radiusPx < 1f) return
        val measured = deltaDeg / (move.px / move.radiusPx)
        if (gain.isNaN()) {
            if (abs(deltaDeg) < NO_EFFECT_DEG) {
                failedProbes++
                if (failedProbes >= 2) gaveUp = true
            } else {
                gain = clampGain(measured)
                consistent = 1
            }
        } else if (abs(deltaDeg) >= SMALL_DELTA_DEG) {
            val ratio = measured / gain
            if (ratio in 0.5f..2.0f) {
                gain = clampGain(0.6f * gain + 0.4f * measured)
                consistent++
            } else {
                // Gain berubah drastis: percayai ukuran terbaru, dan kecilkan langkah lagi sampai terbukti.
                gain = clampGain(measured)
                consistent = 0
            }
        }
    }

    private fun clampGain(g: Float): Float = sign(g) * abs(g).coerceIn(GAIN_MIN, GAIN_MAX)

    private companion object {
        const val MAX_ATTEMPTS = 16
        const val PROBE_RAD = 0.08f          // swipe percobaan: sudut jari kecil (~4,6 derajat bila bidikan mengikuti jari 1:1)
        const val DAMPING = 0.85f            // terapkan sebagian koreksi supaya tidak melampaui sasaran
        const val STEP_CAP_DEG = 6f          // batas koreksi per swipe sebelum gain terbukti
        const val STEP_CAP_CONFIRMED_DEG = 15f
        const val MIN_PX = 3f
        const val GAIN_MIN = 5f
        const val GAIN_MAX = 250f
        const val NO_EFFECT_DEG = 0.15f      // perubahan lebih kecil dari ini = swipe tidak berpengaruh
        const val SMALL_DELTA_DEG = 0.4f     // perubahan sekecil ini tidak dipakai memperbarui gain
    }
}
