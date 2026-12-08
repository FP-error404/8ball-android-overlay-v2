package com.poolpredictor2.geometry

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Geometri dua garis prediksi. Garis target dapat terdiri dari beberapa segmen kontinu. */
object ShotGeometry {
    /**
     * AREA POKET (kali radius bola) di sekitar titik poket. Lubang poket terukur: pojok sekitar 20,5 px
     * (1,9R), samping sekitar 14,5 px (1,3R), dan titik poket di tepi kotak ROI duduk sekitar 7 px di luar
     * pusat lubang. Bola dianggap masuk begitu PUSATNYA menyentuh area ini (bola sudah menutupi lubang),
     * lalu jalur berhenti. Tidak ada lagi syarat "garis harus lewat dalam 13 px dari tengah poket":
     * itu bikin garis yang jelas-jelas sudah masuk area poket tetap memantul keluar.
     * Pusat bola di bantalan hanya bisa sampai batas inset, jadi area harus cukup besar supaya tersentuh
     * sebelum bantalan (di pojok, titik inset berjarak sekitar 1,4R dan titik pantul bisa sampai sekitar 2,8R).
     */
    private const val POCKET_CORNER_AREA_RADII = 3.2f   // sekitar 35 px (nilai yang sudah dites di game)
    private const val POCKET_SIDE_AREA_RADII = 2.4f     // sekitar 26 px

    /**
     * POCKET SNAPPING dengan histeresis. Poket yang barusan "menarik" garis (snapHoldPocket) dilepas
     * hanya kalau jalur menjauh lebih dari area x faktor ini. Tanpa ini, jalur yang pas di batas area
     * bolak-balik antara "masuk poket" dan "mantul keluar" tiap frame (ujung garis loncat jauh).
     */
    private const val POCKET_RELEASE_FACTOR = 1.15f

    /** Toleransi serempet (kali 2R) saat ujung garis game dipakai sebagai wasit. */
    private const val GAME_LINE_GRAZE_FACTOR = 1.25f

    /**
     * Garis 2 memantul di HIDUNG CUSHION, bukan di tepi kotak ROI. Kotak ROI (TableBounds, tidak diubah)
     * mencakup pita cushion: terukur 14-15 px dari tepi ROI ke hidung cushion di keempat sisi (1,3R).
     * Jadi batas pantul pusat bola = tepi ROI digeser (R + 1,3R). Dengan batas lama (hanya R), garis
     * memantul di tengah pita cushion sehingga tampak menembus cushion.
     */
    private const val CUSHION_THICKNESS_RADII = 1.3f

    /**
     * Batas panjang total Garis 2 (kali diagonal meja). Dulu 1 diagonal, sehingga pada pukulan pantul jauh
     * garis kehabisan panjang di tengah meja (tidak sampai) dan titik ujungnya ikut bergeser tiap kali
     * posisi bola bergetar. Dengan batas ini garis selalu berakhir di kejadian nyata (poket, cushion, bola),
     * jadi ujungnya ditentukan geometri, bukan sisa panjang.
     */
    private const val TARGET_PATH_MAX_DIAGONALS = 2.5f

    /**
     * Bola "objek" yang pusatnya lebih dekat dari ini (kali radius) ke bola putih mustahil bola asli
     * (dua bola minimal 2R). Itu bola putih sendiri yang kadang ikut terdeteksi sebagai bola target.
     */
    private const val CUE_PHANTOM_RADII = 1.5f

    /** Jumlah pantulan cushion yang dihitung. Setelah pantulan ini: poket -> berhenti di poket; cushion lagi -> berhenti. */
    private const val MAX_RAIL_BOUNCES = 1
    private const val EPSILON = 0.05f
    private const val MIN_OVERRIDE_COS = 0.819f   // cos(35 derajat)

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

    data class LineSegment(val start: Vec2, val end: Vec2)

    data class TableBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val diagonal: Float get() = hypot(width, height)
    }

    data class BallState(val number: Int, val position: Vec2, val isPocketed: Boolean = false)

    enum class TargetPathStatus {
        VALID_POCKET,
        BLOCKED_BY_BALL,
        BLOCKED_BY_RAIL,
        PATH_LIMIT_REACHED,
        MAX_BOUNCES_REACHED
    }

    data class ShotPredictionResult(
        val cueLine: LineSegment?,
        val ghostBallCenter: Vec2?,
        val targetBallNumber: Int?,
        val targetLine: List<LineSegment>,
        val targetPathStatus: TargetPathStatus?,
        val targetEndpoint: Vec2?,
        // Poket yang menarik (snap) ujung Garis 2; null kalau tidak ada. Kirim balik lewat snapHoldPocket frame berikutnya.
        val snappedPocket: Vec2? = null
    )

    private enum class EventType { POCKET, RAIL, BALL }
    private data class Event(val distance: Float, val type: EventType, val point: Vec2, val normal: Vec2? = null, val ball: BallState? = null)

    fun calculateShot(
        cueBall: BallState,
        objectBalls: List<BallState>,
        pockets: List<Vec2>,
        tableBounds: TableBounds,
        ballRadius: Float,
        aimAngleRad: Float,
        cuePower: Float,
        // Arah bola target dari garis putih bawaan game (vektor satuan) dan posisi bola tempat garis itu
        // terbaca. Dipakai hanya kalau bola target hasil hitungan sama dengan bola itu; kalau tidak
        // (atau null) arah tetap dari hitungan ghost ball. Ghost 2R TIDAK berubah.
        targetDirOverride: Vec2? = null,
        targetDirOverrideAt: Vec2? = null,
        // Poket yang menarik garis di frame sebelumnya (histeresis magnet poket); null = tidak ada.
        snapHoldPocket: Vec2? = null,
        // Jarak dari pusat bola putih sampai UJUNG garis putih bawaan game (px, koordinat yang sama dengan bola).
        // Ujung itu adalah titik tabrakan pertama menurut game. Kalau diberikan, bola yang dikenai dipilih
        // yang tabrakannya paling dekat dengan ujung garis itu (toleransi serempet dilonggarkan), jadi
        // serempetan tipis (selisih 1-3 px) tidak lagi lolos ke bola di belakangnya.
        gameLineLength: Float? = null
    ): ShotPredictionResult {
        // Buang bola hantu di posisi bola putih (bola putih ikut terdeteksi sebagai bola target) supaya
        // garis pantul tidak menabrak/membelok di bola putih.
        val balls = objectBalls.filter {
            (it.position - cueBall.position).length() >= ballRadius * CUE_PHANTOM_RADII
        }
        val clampedPower = cuePower.coerceIn(0.05f, 1.0f)
        val aimDir = Vec2(cos(aimAngleRad), sin(aimAngleRad)).normalized()
        // Pertahankan model jarak cue yang sudah ada; batas simulasi Garis 2 memakai diagonal meja.
        val maxCueDistance = tableBounds.diagonal * 1.35f *
            (clampedPower * clampedPower * 0.85f + clampedPower * 0.15f)
        val collisionRadius = ballRadius * 2f

        var closestHitDist = Float.MAX_VALUE
        var hitTargetBall: BallState? = null
        if (gameLineLength != null && gameLineLength > 0f) {
            // Wasit = ujung garis game: ambil bola dengan jarak tabrakan terdekat ke ujung garis (maks 3R selisih).
            val tolerantSq = (collisionRadius * GAME_LINE_GRAZE_FACTOR) * (collisionRadius * GAME_LINE_GRAZE_FACTOR)
            var bestGap = ballRadius * 3f
            for (ball in balls) {
                if (ball.isPocketed || ball.number == 0) continue
                val toBall = ball.position - cueBall.position
                val projection = toBall.dot(aimDir)
                if (projection <= 0f) continue
                val perpendicularSq = max(0f, toBall.dot(toBall) - projection * projection)
                if (perpendicularSq >= tolerantSq) continue
                val offset = sqrt(max(0f, collisionRadius * collisionRadius - perpendicularSq))
                val hitDistance = projection - offset
                if (hitDistance <= 0f) continue
                val gap = kotlin.math.abs(hitDistance - gameLineLength)
                if (gap < bestGap) {
                    bestGap = gap
                    closestHitDist = hitDistance
                    hitTargetBall = ball
                }
            }
        }
        if (hitTargetBall == null) {
            for (ball in balls) {
                if (ball.isPocketed || ball.number == 0) continue
                val toBall = ball.position - cueBall.position
                val projection = toBall.dot(aimDir)
                if (projection <= 0f) continue
                val perpendicularSq = max(0f, toBall.dot(toBall) - projection * projection)
                if (perpendicularSq >= collisionRadius * collisionRadius) continue
                val offset = sqrt(collisionRadius * collisionRadius - perpendicularSq)
                val hitDistance = projection - offset
                if (hitDistance > 0f && hitDistance < closestHitDist) {
                    closestHitDist = hitDistance
                    hitTargetBall = ball
                }
            }
        }

        val target = hitTargetBall
        if (target == null) {
            return ShotPredictionResult(
                clipLineToBounds(cueBall.position, cueBall.position + aimDir * maxCueDistance, tableBounds),
                null, null, emptyList(), null, null
            )
        }
        if (maxCueDistance <= closestHitDist) {
            return ShotPredictionResult(
                clipLineToBounds(cueBall.position, cueBall.position + aimDir * maxCueDistance, tableBounds),
                null, null, emptyList(), null, null
            )
        }

        val ghost = cueBall.position + aimDir * closestHitDist
        val impactNormal = (target.position - ghost).normalized()
        val correctedGhost = target.position - impactNormal * collisionRadius
        val cueLine = clipLineToBounds(cueBall.position, correctedGhost, tableBounds)
        val initialDirection = chooseTargetDirection(
            computed = impactNormal,
            targetPos = target.position,
            stubDir = targetDirOverride,
            stubAt = targetDirOverrideAt,
            ballRadius = ballRadius
        )

        val targetSegments = mutableListOf<LineSegment>()
        var position = target.position
        var direction = initialDirection
        var distanceRemaining = (tableBounds.diagonal * TARGET_PATH_MAX_DIAGONALS).coerceAtLeast(0f)
        var railBounces = 0
        var status: TargetPathStatus = TargetPathStatus.PATH_LIMIT_REACHED
        var finished = false
        var snappedPocket: Vec2? = null

        while (!finished && distanceRemaining > EPSILON) {
            val event = findNearestEvent(
                position, direction, balls, target.number, pockets,
                tableBounds, ballRadius, snapHoldPocket
            )

            if (event == null || event.distance > distanceRemaining) {
                val end = position + direction * distanceRemaining
                addSegment(targetSegments, position, end)
                position = end
                distanceRemaining = 0f
                status = TargetPathStatus.PATH_LIMIT_REACHED
                break
            }

            val travel = event.distance.coerceAtLeast(0f)
            addSegment(targetSegments, position, event.point)
            distanceRemaining -= travel
            position = event.point

            when (event.type) {
                EventType.POCKET -> {
                    // Marker sengaja berada di pusat pocket, bukan di titik masuk capture radius.
                    position = event.point
                    snappedPocket = event.point
                    status = TargetPathStatus.VALID_POCKET
                    finished = true
                }
                EventType.RAIL -> {
                    val normal = event.normal ?: Vec2(0f, 0f)
                    val reflected = (direction - normal * (2f * direction.dot(normal))).normalized()
                    railBounces++
                    if (railBounces > MAX_RAIL_BOUNCES || reflected.length() < 1e-5f) {
                        status = TargetPathStatus.MAX_BOUNCES_REACHED
                        finished = true
                    } else {
                        status = TargetPathStatus.BLOCKED_BY_RAIL
                        direction = reflected
                        position += direction * EPSILON
                        distanceRemaining = (distanceRemaining - EPSILON).coerceAtLeast(0f)
                    }
                }
                EventType.BALL -> {
                    val obstacle = event.ball
                    val normal = if (obstacle != null) (obstacle.position - position).normalized() else Vec2(0f, 0f)
                    val tangential = direction - normal * direction.dot(normal)
                    if (tangential.length() < 1e-3f) {
                        status = TargetPathStatus.BLOCKED_BY_BALL
                        finished = true
                    } else {
                        status = TargetPathStatus.BLOCKED_BY_BALL
                        direction = tangential.normalized()
                        position += direction * EPSILON
                        distanceRemaining = (distanceRemaining - EPSILON).coerceAtLeast(0f)
                    }
                }
            }
        }

        if (!finished && distanceRemaining <= EPSILON) status = TargetPathStatus.PATH_LIMIT_REACHED
        if (targetSegments.isEmpty()) {
            targetSegments += LineSegment(target.position, position)
        }
        return ShotPredictionResult(
            cueLine = cueLine,
            ghostBallCenter = if (isPointInsideBounds(correctedGhost, tableBounds)) correctedGhost else null,
            targetBallNumber = target.number,
            targetLine = targetSegments,
            targetPathStatus = status,
            targetEndpoint = position,
            snappedPocket = snappedPocket
        )
    }

    /**
     * Arah awal bola target. Garis putih bawaan game dihitung mesin game, jadi lebih akurat daripada
     * arah (target - ghost) dari gambar. Dipakai hanya kalau:
     * - posisi bola tempat garis itu terbaca <= 1,5 radius dari bola target hasil hitungan, dan
     * - selisihnya dari arah hitungan <= sekitar 35 derajat (di luar itu hampir pasti salah baca).
     */
    private fun chooseTargetDirection(
        computed: Vec2,
        targetPos: Vec2,
        stubDir: Vec2?,
        stubAt: Vec2?,
        ballRadius: Float
    ): Vec2 {
        if (stubDir == null || stubAt == null) return computed
        val dir = stubDir.normalized()
        if (dir.length() < 1e-5f) return computed
        if ((targetPos - stubAt).length() > ballRadius * 1.5f) return computed
        if (dir.dot(computed) < MIN_OVERRIDE_COS) return computed
        return dir
    }

    private fun findNearestEvent(
        origin: Vec2,
        direction: Vec2,
        balls: List<BallState>,
        movingBallNumber: Int,
        pockets: List<Vec2>,
        bounds: TableBounds,
        radius: Float,
        holdPocket: Vec2? = null
    ): Event? {
        var nearest: Event? = null
        fun consider(candidate: Event?) {
            if (candidate != null && candidate.distance > EPSILON &&
                (nearest == null || candidate.distance < nearest!!.distance)) nearest = candidate
        }

        // ---- Poket dulu, baru cushion ----
        // Pocket capture: disapu sepanjang jalur. Begitu jalur menyentuh AREA POKET (lihat konstanta di atas)
        // sebelum bantalan / bola lain, bola dianggap masuk dan jalur berhenti (tidak memantul lagi).
        // Urutan poket vs cushion diputuskan dengan batas rail lama (tepi ROI digeser R): itu aturan yang sudah
        // dites di game. Kalau bukan poket, garis TIDAK dipaksa ke poket: ia memantul di hidung cushion.
        var legacyT = Float.MAX_VALUE
        val lMinX = bounds.left + radius
        val lMaxX = bounds.right - radius
        val lMinY = bounds.top + radius
        val lMaxY = bounds.bottom - radius
        if (direction.x < -1e-6f) {
            val t = (lMinX - origin.x) / direction.x
            if (t > EPSILON && t < legacyT) legacyT = t
        } else if (direction.x > 1e-6f) {
            val t = (lMaxX - origin.x) / direction.x
            if (t > EPSILON && t < legacyT) legacyT = t
        }
        if (direction.y < -1e-6f) {
            val t = (lMinY - origin.y) / direction.y
            if (t > EPSILON && t < legacyT) legacyT = t
        } else if (direction.y > 1e-6f) {
            val t = (lMaxY - origin.y) / direction.y
            if (t > EPSILON && t < legacyT) legacyT = t
        }

        val centerX = (bounds.left + bounds.right) / 2f
        var pocketEvent: Event? = null
        for (pocket in pockets) {
            val toPocket = pocket - origin
            val projection = toPocket.dot(direction)
            if (projection <= 0f) continue
            val isSide = abs(pocket.x - centerX) < radius * 3f
            val baseArea = (if (isSide) POCKET_SIDE_AREA_RADII else POCKET_CORNER_AREA_RADII) * radius
            // Histeresis: poket yang frame lalu menarik garis dilepas lebih sulit.
            val held = holdPocket != null && (pocket - holdPocket).length() < radius * 0.5f
            val pocketArea = if (held) baseArea * POCKET_RELEASE_FACTOR else baseArea
            val perpendicular = abs(direction.x * toPocket.y - direction.y * toPocket.x)
            if (perpendicular > pocketArea) continue
            val entryOffset = sqrt(max(0f, pocketArea * pocketArea - perpendicular * perpendicular))
            // Kalau bola sudah berada di dalam area poket (entry <= 0), langsung masuk (jarak sangat kecil).
            val entryDistance = max(projection - entryOffset, EPSILON * 2f)
            // Poket baru menang atas cushion kalau area poket tersentuh sebelum rail (aturan lama).
            if (entryDistance > legacyT) continue
            val current = pocketEvent
            if (current == null || entryDistance < current.distance) {
                // Simpan pusat pocket sebagai endpoint, tetapi jarak event adalah saat masuk area poket.
                pocketEvent = Event(entryDistance, EventType.POCKET, pocket)
            }
        }

        if (pocketEvent != null) {
            consider(pocketEvent)
        } else {
            // Cushion: pantul di HIDUNG cushion (tepi ROI digeser R + tebal cushion), bukan di tepi ROI.
            val noseInset = radius * (1f + CUSHION_THICKNESS_RADII)
            val minX = bounds.left + noseInset
            val maxX = bounds.right - noseInset
            val minY = bounds.top + noseInset
            val maxY = bounds.bottom - noseInset
            // Pusat bola sudah di luar hidung cushion (mis. bola menempel cushion dan posisinya meleset
            // beberapa px) dan arahnya keluar: pantul langsung, jangan digambar menembus cushion.
            if (origin.x < minX && direction.x < -1e-6f) {
                consider(Event(EPSILON * 1.2f, EventType.RAIL, origin, Vec2(1f, 0f)))
            } else if (origin.x > maxX && direction.x > 1e-6f) {
                consider(Event(EPSILON * 1.2f, EventType.RAIL, origin, Vec2(-1f, 0f)))
            }
            if (origin.y < minY && direction.y < -1e-6f) {
                consider(Event(EPSILON * 1.2f, EventType.RAIL, origin, Vec2(0f, 1f)))
            } else if (origin.y > maxY && direction.y > 1e-6f) {
                consider(Event(EPSILON * 1.2f, EventType.RAIL, origin, Vec2(0f, -1f)))
            }
            if (direction.x < -1e-6f) {
                val t = (minX - origin.x) / direction.x
                if (t > EPSILON) consider(Event(t, EventType.RAIL, origin + direction * t, Vec2(1f, 0f)))
            } else if (direction.x > 1e-6f) {
                val t = (maxX - origin.x) / direction.x
                if (t > EPSILON) consider(Event(t, EventType.RAIL, origin + direction * t, Vec2(-1f, 0f)))
            }
            if (direction.y < -1e-6f) {
                val t = (minY - origin.y) / direction.y
                if (t > EPSILON) consider(Event(t, EventType.RAIL, origin + direction * t, Vec2(0f, 1f)))
            } else if (direction.y > 1e-6f) {
                val t = (maxY - origin.y) / direction.y
                if (t > EPSILON) consider(Event(t, EventType.RAIL, origin + direction * t, Vec2(0f, -1f)))
            }
        }

        // Tumbukan bola: ray-circle dengan radius gabungan 2R.
        val combinedRadius = radius * 2f
        for (ball in balls) {
            if (ball.isPocketed || ball.number == 0 || ball.number == movingBallNumber) continue
            val toBall = ball.position - origin
            val projection = toBall.dot(direction)
            if (projection <= 0f) continue
            val perpendicularSq = max(0f, toBall.dot(toBall) - projection * projection)
            val radiusSq = combinedRadius * combinedRadius
            if (perpendicularSq >= radiusSq) continue
            val distance = projection - sqrt(max(0f, radiusSq - perpendicularSq))
            if (distance <= EPSILON) continue
            val contact = origin + direction * distance
            consider(Event(distance, EventType.BALL, contact, ball = ball))
        }
        return nearest
    }

    private fun addSegment(segments: MutableList<LineSegment>, start: Vec2, end: Vec2) {
        if ((end - start).length() > 0.1f) segments += LineSegment(start, end)
    }

    private fun isPointInsideBounds(point: Vec2, bounds: TableBounds): Boolean =
        point.x in bounds.left..bounds.right && point.y in bounds.top..bounds.bottom

    fun clipLineToBounds(p0: Vec2, p1: Vec2, bounds: TableBounds): LineSegment? {
        val dx = p1.x - p0.x
        val dy = p1.y - p0.y
        var t0 = 0f
        var t1 = 1f
        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(p0.x - bounds.left, bounds.right - p0.x, p0.y - bounds.top, bounds.bottom - p0.y)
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
        return LineSegment(
            Vec2(p0.x + t0 * dx, p0.y + t0 * dy),
            Vec2(p0.x + t1 * dx, p0.y + t1 * dy)
        )
    }
}
