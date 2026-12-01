package com.poolpredictor2.geometry

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mesin kalkulasi geometri tembakan 8-Ball Pool (Android Overlay).
 *
 * ATURAN MUTLAK:
 * 1. Hanya menghasilkan maksimal 2 segmen garis:
 *    - Line 1: Cue Ball -> Titik Tumbukan (Ghost Ball)
 *    - Line 2: Target Ball -> Arah Pocket
 * 2. Panjang garis dipengaruhi langsung oleh nilai cuePower (0.0f - 1.0f).
 *    - Power kecil = garis berhenti di tengah jalan sebelum mencapai target/pocket.
 *    - Power cukup = garis penuh sampai titik tumbukan / pocket.
 * 3. Semua koordinat garis di-clip ketat di dalam batas meja (TableBounds).
 *
 * PERBAIKAN v2 - POCKET SNAP SUDUT:
 * v1 cuma snap kalo garis target lewat pocket dalam 1.4*radius. Meleset 3 derajat
 * aja langsung gagal, garis ke-2 lari ke pinggir meja (foto 2 hijau ke atas,
 * foto 4 ungu ke kanan). v2 snap kalo pocket masih dalam 15 derajat dari arah
 * target, garis ke-2 dibelokin ke tengah pocket. Ghost juga dipastiin nempel
 * pas di pinggir bola.
 *
 * PERBAIKAN v3 - GARIS TARGET JUJUR (tanpa snap):
 * Snap 15 derajat bikin garis menunjukkan "masuk" padahal bola jalan lurus sesuai arah
 * tumbukan asli dan kena rahang pocket (15 derajat di jarak 300 px = sekitar 80 px,
 * sedangkan toleransi pocket cuma sekitar 13 px). v3: garis ke-2 SELALU lurus sesuai arah
 * asli (ghost -> tengah target). Garis berhenti di pocket hanya kalau jalur aslinya lewat
 * dalam POCKET_TOLERANCE_RADII * radius bola (sekitar 13 px) dari tengah pocket. Kalau tidak,
 * garis terus lurus (sampai habis power / batas meja) dan jelas kelihatan meleset.
 */
object ShotGeometry {

    /**
     * Toleransi jarak tegak lurus jalur bola ke TENGAH pocket (kali radius bola) supaya dianggap masuk.
     * Lubang pocket ukur sekitar 24 px, bola 11 px -> pusat bola boleh meleset sekitar 13 px (= 1,2R).
     */
    private const val POCKET_TOLERANCE_RADII = 1.2f

    data class Vec2(val x: Float, val y: Float) {
        operator fun plus(other: Vec2) = Vec2(x + other.x, y + other.y)
        operator fun minus(other: Vec2) = Vec2(x - other.x, y - other.y)
        operator fun times(scalar: Float) = Vec2(x * scalar, y * scalar)

        fun length(): Float = hypot(x, y)

        fun normalized(): Vec2 {
            val len = length()
            return if (len > 1e-5f) Vec2(x / len, y / len) else Vec2(0f, 0f)
        }

        fun dot(other: Vec2): Float = x * other.x + y * other.y
    }

    data class LineSegment(
        val start: Vec2,
        val end: Vec2
    )

    data class TableBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val diagonal: Float get() = hypot(width, height)
    }

    data class BallState(
        val number: Int,
        val position: Vec2,
        val isPocketed: Boolean = false
    )

    data class ShotPredictionResult(
        val cueLine: LineSegment?,        // Garis 1: Cue -> Ghost Ball (warna putih)
        val ghostBallCenter: Vec2?,       // Posisi ghost ball saat tumbukan
        val targetBallNumber: Int?,       // Nomor bola target (1..15) untuk pewarnaan garis 2
        val targetLine: LineSegment?      // Garis 2: Target Ball -> Pocket (warna sesuai bola)
    )

    fun calculateShot(
        cueBall: BallState,
        objectBalls: List<BallState>,
        pockets: List<Vec2>,
        tableBounds: TableBounds,
        ballRadius: Float,
        aimAngleRad: Float,
        cuePower: Float
    ): ShotPredictionResult {
        val clampedPower = cuePower.coerceIn(0.05f, 1.0f)
        val aimDir = Vec2(cos(aimAngleRad), sin(aimAngleRad)).normalized()

        val maxEnergyDistance = tableBounds.diagonal * 1.35f * (clampedPower * clampedPower * 0.85f + clampedPower * 0.15f)

        val collisionRadius = ballRadius * 2.0f
        var closestHitDist = Float.MAX_VALUE
        var hitTargetBall: BallState? = null
        var ghostCenter: Vec2? = null

        for (ball in objectBalls) {
            if (ball.isPocketed || ball.number == 0) continue

            val toBall = ball.position - cueBall.position
            val proj = toBall.dot(aimDir)
            if (proj <= 0f) continue

            val perpDistSq = toBall.dot(toBall) - proj * proj
            val minHitDistSq = collisionRadius * collisionRadius

            if (perpDistSq < minHitDistSq) {
                val offset = sqrt(max(0f, minHitDistSq - perpDistSq))
                val impactDist = proj - offset
                if (impactDist > 0f && impactDist < closestHitDist) {
                    closestHitDist = impactDist
                    hitTargetBall = ball
                    ghostCenter = cueBall.position + (aimDir * impactDist)
                }
            }
        }

        if (hitTargetBall == null || ghostCenter == null) {
            val rawCueEnd = cueBall.position + (aimDir * maxEnergyDistance)
            val clippedCue = clipLineToBounds(cueBall.position, rawCueEnd, tableBounds)
            return ShotPredictionResult(
                cueLine = clippedCue,
                ghostBallCenter = null,
                targetBallNumber = null,
                targetLine = null
            )
        }

        if (maxEnergyDistance <= closestHitDist) {
            val shortCueEnd = cueBall.position + (aimDir * maxEnergyDistance)
            val clippedShortCue = clipLineToBounds(cueBall.position, shortCueEnd, tableBounds)
            return ShotPredictionResult(
                cueLine = clippedShortCue,
                ghostBallCenter = null,
                targetBallNumber = null,
                targetLine = null
            )
        }

        val clippedCueLine = clipLineToBounds(cueBall.position, ghostCenter, tableBounds)
        // Arah pantulan awal: dari ghost ke tengah target.
        var impactNormal = (hitTargetBall.position - ghostCenter).normalized()
        // Pastiin ghost nempel pas di pinggir bola: jarak ghost-target harus 2*radius.
        // Kalo gara-gara error sudut ghost-nya melayang / ketancep, dikoreksi ke sini.
        val correctedGhost = hitTargetBall.position - (impactNormal * collisionRadius)
        ghostCenter = correctedGhost
        // Hitung ulang arah pantulan dari ghost yang udah dikoreksi (sama, tapi aman).
        impactNormal = (hitTargetBall.position - ghostCenter).normalized()

        val cutEfficiency = max(0.15f, aimDir.dot(impactNormal))
        val remainingDistance = (maxEnergyDistance - closestHitDist) * cutEfficiency

        // Garis target SELALU lurus sesuai arah tumbukan asli (tidak dibengkokkan ke pocket).
        // Panjangnya berhenti di pocket hanya kalau jalur aslinya memang masuk pocket.
        val targetDist = resolveTargetDistance(
            targetPos = hitTargetBall.position,
            targetDir = impactNormal,
            pockets = pockets,
            maxAllowedDist = remainingDistance,
            ballRadius = ballRadius
        )

        val rawTargetEnd = hitTargetBall.position + (impactNormal * targetDist)
        val clippedTargetLine = clipLineToBounds(hitTargetBall.position, rawTargetEnd, tableBounds)

        return ShotPredictionResult(
            cueLine = clippedCueLine,
            ghostBallCenter = if (isPointInsideBounds(ghostCenter, tableBounds)) ghostCenter else null,
            targetBallNumber = hitTargetBall.number,
            targetLine = clippedTargetLine
        )
    }

    /**
     * Panjang garis target. Arah TIDAK diubah (selalu arah tumbukan asli).
     * Kalau jalur lurus bola lewat dalam POCKET_TOLERANCE_RADII * radius dari tengah sebuah pocket,
     * garis berhenti di pocket itu (pocket terdekat di sepanjang jalur). Kalau tidak ada, garis
     * terus lurus sepanjang sisa power (nanti di-clip ke batas meja) sehingga meleset kelihatan jelas.
     */
    private fun resolveTargetDistance(
        targetPos: Vec2,
        targetDir: Vec2,
        pockets: List<Vec2>,
        maxAllowedDist: Float,
        ballRadius: Float
    ): Float {
        val tolerance = POCKET_TOLERANCE_RADII * ballRadius

        var bestProj = Float.MAX_VALUE
        var found = false

        for (pocket in pockets) {
            val toPocket = pocket - targetPos
            if (toPocket.length() < 1e-5f) continue

            // proj = jarak sepanjang jalur sampai titik terdekat ke tengah pocket (harus di depan bola).
            val proj = toPocket.dot(targetDir)
            if (proj <= 0f) continue

            // perp = jarak tegak lurus tengah pocket ke jalur lurus bola.
            val perp = abs(targetDir.x * toPocket.y - targetDir.y * toPocket.x)
            if (perp > tolerance) continue

            if (proj < bestProj) {
                bestProj = proj
                found = true
            }
        }

        if (found) {
            // Kalo power kurang buat sampe pocket, jangan dipaksa sampe pocket, berhenti sesuai power.
            // Toleransi 1.25x biar yang powernya udah hampir cukup tetep nyampe ke lubang.
            val reach = maxAllowedDist * 1.25f
            if (bestProj <= reach + ballRadius) {
                return minOf(bestProj, reach)
            }
        }
        // Tidak masuk pocket: garis jalan lurus sesuai fisika, berhenti sesuai power.
        return maxAllowedDist
    }

    private fun isPointInsideBounds(p: Vec2, b: TableBounds): Boolean {
        return p.x in b.left..b.right && p.y in b.top..b.bottom
    }

    fun clipLineToBounds(p0: Vec2, p1: Vec2, bounds: TableBounds): LineSegment? {
        val dx = p1.x - p0.x
        val dy = p1.y - p0.y

        var t0 = 0.0f
        var t1 = 1.0f

        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(
            p0.x - bounds.left,
            bounds.right - p0.x,
            p0.y - bounds.top,
            bounds.bottom - p0.y
        )

        for (i in 0..3) {
            if (p[i] == 0f) {
                if (q[i] < 0f) return null
            } else {
                val t = q[i] / p[i]
                if (p[i] < 0f) {
                    if (t > t1) return null
                    if (t > t0) t0 = t
                } else {
                    if (t < t0) return null
                    if (t < t1) t1 = t
                }
            }
        }

        if (t0 > t1) return null

        val clippedStart = Vec2(p0.x + t0 * dx, p0.y + t0 * dy)
        val clippedEnd = Vec2(p0.x + t1 * dx, p0.y + t1 * dy)
        return LineSegment(clippedStart, clippedEnd)
    }
}
