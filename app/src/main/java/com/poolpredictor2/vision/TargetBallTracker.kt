package com.poolpredictor2.vision

import android.os.SystemClock
import com.poolpredictor2.Config
import com.poolpredictor2.geometry.ShotGeometry
import kotlin.math.hypot

/**
 * Temporal tracker sederhana untuk menstabilkan deteksi bola target tiap ~120ms.
 * - Matching: nearest-neighbor, jarak pusat < 1.0 * diameter bola (2 * ballRadius).
 * - Hold: tahan posisi maksimal 3 frame / 250ms sebelum benar-benar dihapus.
 */
class TargetBallTracker {

    private data class TrackedBall(
        val id: Int,
        var x: Float,
        var y: Float,
        var radius: Float,
        var appearance: TargetBallAppearance?,
        var isPocketed: Boolean = false,
        var missedFrames: Int = 0,
        var lastSeenMs: Long = 0L
    )

    private val tracks = mutableListOf<TrackedBall>()
    private var nextId = 1

    fun reset() {
        tracks.clear()
        nextId = 1
    }

    fun update(
        result: TargetBallResult?,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): TargetBallResult {
        val rawBalls = result?.balls.orEmpty()
        val rawAppearances = result?.appearances.orEmpty()
        val baseRadius = (result?.ballRadius ?: 0f).coerceAtLeast(0f)

        val matchedIds = mutableSetOf<Int>()

        for (ball in rawBalls) {
            val r = if (baseRadius > 0f) baseRadius else 0.015f
            val matchThreshold = (2f * r).coerceAtLeast(0.008f)
            var bestTrack: TrackedBall? = null
            var bestDist = matchThreshold

            val app = rawAppearances[ball.number]

            for (track in tracks) {
                if (track.id in matchedIds) continue

                // Jarak tetap menjadi gate utama. Jika detector memberi informasi
                // visual yang cukup, warna/pola dipakai sebagai tie-breaker supaya
                // dua bola yang berdekatan tidak mudah tertukar saat satu frame noisy.
                val dist = hypot(
                    (ball.position.x - track.x).toDouble(),
                    (ball.position.y - track.y).toDouble()
                ).toFloat()
                if (dist >= bestDist) continue

                val visualMismatch = when {
                    track.appearance == null || app == null -> false
                    track.appearance!!.color == TargetBallColor.UNKNOWN ||
                        app.color == TargetBallColor.UNKNOWN -> false
                    track.appearance!!.color != app.color -> true
                    track.appearance!!.pattern != TargetBallPattern.UNKNOWN &&
                        app.pattern != TargetBallPattern.UNKNOWN &&
                        track.appearance!!.pattern != app.pattern -> true
                    else -> false
                }

                if (!visualMismatch || bestTrack == null) {
                    bestDist = dist
                    bestTrack = track
                }
            }

            if (bestTrack != null) {
                // Deadband: getaran deteksi yang kecil tidak boleh menggeser bola, kalau tidak
                // arah garis target ikut bergoyang walau tidak ada yang disentuh.
                val moved = hypot(
                    (ball.position.x - bestTrack.x).toDouble(),
                    (ball.position.y - bestTrack.y).toDouble()
                ).toFloat()
                if (moved > 0.25f * r) {
                    bestTrack.x = ball.position.x
                    bestTrack.y = ball.position.y
                }
                bestTrack.radius = r
                bestTrack.appearance = app ?: bestTrack.appearance
                bestTrack.isPocketed = ball.isPocketed
                bestTrack.missedFrames = 0
                bestTrack.lastSeenMs = nowMs
                matchedIds.add(bestTrack.id)
            } else {
                val id = nextId++
                tracks.add(
                    TrackedBall(
                        id = id,
                        x = ball.position.x,
                        y = ball.position.y,
                        radius = r,
                        appearance = app,
                        isPocketed = ball.isPocketed,
                        missedFrames = 0,
                        lastSeenMs = nowMs
                    )
                )
                matchedIds.add(id)
            }
        }

        val iterator = tracks.iterator()
        while (iterator.hasNext()) {
            val track = iterator.next()
            if (track.id !in matchedIds) {
                track.missedFrames += 1
                val elapsedMs = nowMs - track.lastSeenMs
                if (track.missedFrames > Config.TARGET_TRACK_HOLD_FRAMES ||
                    elapsedMs > Config.TARGET_TRACK_HOLD_MS
                ) {
                    iterator.remove()
                }
            }
        }

        val sorted = tracks.sortedWith(compareBy({ it.x }, { it.y }))
        val outBalls = ArrayList<ShotGeometry.BallState>(sorted.size)
        val outAppearances = LinkedHashMap<Int, TargetBallAppearance>()
        var confSum = 0f
        var confCount = 0

        for (idx in sorted.indices) {
            val t = sorted[idx]
            // Gunakan ID track yang persisten, bukan index hasil sorting.
            // Sorting hanya untuk output yang stabil; identitas bola tetap milik track.
            val internalId = TargetBallDetector.ID_BASE + t.id
            outBalls.add(
                ShotGeometry.BallState(
                    number = internalId,
                    position = ShotGeometry.Vec2(t.x, t.y),
                    isPocketed = t.isPocketed
                )
            )
            t.appearance?.let {
                outAppearances[internalId] = it
                confSum += it.confidence
                confCount++
            }
        }

        val avgConf = if (confCount > 0) confSum / confCount else 0f
        val outRadius = if (baseRadius > 0f) {
            baseRadius
        } else {
            sorted.firstOrNull()?.radius ?: 0f
        }

        return TargetBallResult(
            balls = outBalls,
            appearances = outAppearances,
            confidence = avgConf,
            ballRadius = outRadius
        )
    }
}
