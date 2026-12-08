package com.poolpredictor2

import kotlin.math.abs
import kotlin.math.sign

/**
 * Kontrol loop-tertutup untuk memutar bidikan lewat swipe singgung di meja.
 *
 * Model: bidikan berputar mengikuti jari yang bergerak MELINGKARI bola putih; perubahan sudut ~ gerak
 * tegak lurus / jarak jari dari bola putih. Gain dihitung per radian sudut jari (derajat / (px / jarak)).
 *
 * Dua zona supaya cepat DAN halus:
 *  - COARSE: jari dekat bola putih (radius kecil), satu swipe pendek memutar belasan derajat. Dipakai
 *    saat error besar.
 *  - FINE: jari jauh dari bola putih (radius besar), putaran per px kecil. Dipakai saat error kecil.
 *
 * Gain tiap zona ditaksir dengan kuadrat terkecil berbobot (swipe besar lebih menentukan), bukan
 * rata-rata bergerak, jadi tidak terpengaruh satu pengukuran yang goyang. Zona yang belum punya data
 * meminjam gain zona lain (model sudut), lalu dikoreksi setelah diukur sendiri. Redaman diperkecil
 * setiap kali error berbalik tanda (tanda overshoot).
 *
 * Tidak menyentuh Android; hanya dipanggil dari thread capture.
 */
class AimController {

    enum class Zone { COARSE, FINE }

    /** px bertanda sepanjang garis singgung (positif = menambah sudut layar), pada jarak [radiusPx] dari bola putih. */
    data class Move(val px: Float, val radiusPx: Float, val zone: Zone)

    private class GainEstimator {
        private var sxy = 0f
        private var sxx = 0f
        var samples = 0
            private set

        val gain: Float get() = if (sxx > 1e-6f) sxy / sxx else Float.NaN

        fun add(fingerRad: Float, deltaDeg: Float) {
            sxy = sxy * DECAY + fingerRad * deltaDeg
            sxx = sxx * DECAY + fingerRad * fingerRad
            samples++
        }

        fun clear() {
            sxy = 0f
            sxx = 0f
            samples = 0
        }
    }

    var gaveUp: Boolean = false
        private set

    private val estimators = mapOf(Zone.COARSE to GainEstimator(), Zone.FINE to GainEstimator())
    private var attempts = 0
    private var failedProbes = 0
    private var flips = 0
    private var lastError = Float.NaN
    private var lastZone = Zone.FINE

    /** Gain zona terakhir yang dipakai (derajat per radian jari), NaN bila belum dipelajari; untuk tampilan. */
    val gain: Float get() = gainFor(lastZone)

    val attemptsUsed: Int get() = attempts

    /** Mulai bidikan baru: hitung ulang percobaan, tetap ingat gain yang sudah dipelajari. */
    fun startNewAim() {
        attempts = 0
        failedProbes = 0
        flips = 0
        lastError = Float.NaN
        gaveUp = false
    }

    /** Hapus semua yang dipelajari (misal setelah ganti sensitivitas di game). */
    fun forget() {
        estimators.values.forEach { it.clear() }
        startNewAim()
    }

    /** Kembalikan satu percobaan (swipe ditolak sistem sehingga tidak benar-benar terjadi). */
    fun refundAttempt() {
        if (attempts > 0) attempts--
    }

    private fun gainFor(zone: Zone): Float {
        val own = estimators.getValue(zone).gain
        val g = if (own.isFinite()) {
            own
        } else {
            estimators.getValue(if (zone == Zone.COARSE) Zone.FINE else Zone.COARSE).gain
        }
        return if (g.isFinite() && g != 0f) sign(g) * abs(g).coerceIn(GAIN_MIN, GAIN_MAX) else Float.NaN
    }

    /** Swipe berikutnya untuk memperkecil error (derajat, bertanda), atau null kalau menyerah. */
    fun nextMove(errorDeg: Float, radiusPx: Float, zone: Zone): Move? {
        if (gaveUp || radiusPx < 1f) return null
        if (attempts >= MAX_ATTEMPTS) {
            gaveUp = true
            return null
        }
        attempts++
        lastZone = zone
        if (lastError.isFinite() && errorDeg * lastError < 0f && abs(errorDeg) > 0.5f) flips++
        lastError = errorDeg

        val g = gainFor(zone)
        val fingerRad = if (g.isNaN()) {
            PROBE_RAD
        } else {
            val own = estimators.getValue(zone).samples
            val cap = when (zone) {
                Zone.COARSE -> if (own >= 2) COARSE_CAP_CONFIRMED_DEG else COARSE_CAP_DEG
                Zone.FINE -> FINE_CAP_DEG
            }
            val base = if (zone == Zone.COARSE) COARSE_DAMPING else FINE_DAMPING
            var damp = base
            repeat(flips) { damp *= FLIP_DAMPING }
            val wantDeg = (errorDeg * damp.coerceAtLeast(0.25f)).coerceIn(-cap, cap)
            wantDeg / g
        }
        var px = fingerRad * radiusPx
        if (abs(px) < MIN_PX) px = MIN_PX * (if (px >= 0f) 1f else -1f)
        return Move(px, radiusPx, zone)
    }

    /** Laporkan hasil swipe: perubahan sudut bidik (derajat, bertanda) setelah swipe selesai dan settle. */
    fun onResult(move: Move, deltaDeg: Float) {
        // Jangan latih estimator dari hasil tidak finite, swipe nyaris nol, atau respons
        // yang terlalu besar untuk dianggap sebagai satu pengukuran settle yang bersih.
        if (!move.px.isFinite() || !move.radiusPx.isFinite() || !deltaDeg.isFinite()) return
        if (abs(move.px) < MIN_SAMPLE_PX || move.radiusPx < MIN_SAMPLE_RADIUS_PX) return
        if (abs(deltaDeg) > MAX_SAMPLE_DELTA_DEG) return

        val x = move.px / move.radiusPx
        if (!x.isFinite() || abs(x) < MIN_SAMPLE_RAD) return

        val est = estimators.getValue(move.zone)
        val known = gainFor(move.zone)
        if (known.isNaN()) {
            if (abs(deltaDeg) < NO_EFFECT_DEG) {
                failedProbes++
                if (failedProbes >= 2) gaveUp = true
            } else {
                val measuredGain = deltaDeg / x
                if (measuredGain.isFinite() && abs(measuredGain) in GAIN_MIN..GAIN_MAX) {
                    est.add(x, deltaDeg)
                }
            }
        } else if (abs(deltaDeg) >= SMALL_DELTA_DEG) {
            val ratio = (deltaDeg / x) / known
            // Sampel yang jauh dari model dianggap noise/gerakan belum settle; jangan reset model.
            if (ratio.isFinite() && ratio in MIN_GAIN_RATIO..MAX_GAIN_RATIO) {
                est.add(x, deltaDeg)
            }
        }
    }

    private companion object {
        const val DECAY = 0.75f
        const val MAX_ATTEMPTS = 16
        const val PROBE_RAD = 0.08f
        const val COARSE_DAMPING = 0.9f
        const val FINE_DAMPING = 0.75f
        const val FLIP_DAMPING = 0.6f       // tiap error berbalik tanda (overshoot), redaman dikali ini
        const val COARSE_CAP_DEG = 12f      // batas langkah zona kasar sebelum gainnya terbukti
        const val COARSE_CAP_CONFIRMED_DEG = 35f
        const val FINE_CAP_DEG = 5f
        const val MIN_PX = 3f
        const val GAIN_MIN = 5f
        const val GAIN_MAX = 250f
        const val NO_EFFECT_DEG = 0.15f
        const val SMALL_DELTA_DEG = 0.4f
        const val MIN_SAMPLE_PX = 2f
        const val MIN_SAMPLE_RADIUS_PX = 8f
        const val MIN_SAMPLE_RAD = 0.003f
        const val MAX_SAMPLE_DELTA_DEG = 18f
        const val MIN_GAIN_RATIO = 0.65f
        const val MAX_GAIN_RATIO = 1.55f
    }
}
