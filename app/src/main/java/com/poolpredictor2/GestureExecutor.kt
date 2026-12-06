package com.poolpredictor2

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot
import kotlin.random.Random

/** Executes screen gestures for the optional Auto Play feature. */
class GestureExecutor : AccessibilityService() {

    /** IDLE: tidak ada gesture. RUNNING: gesture sedang jalan. CANCELLING: pembatalan sedang diproses. */
    private enum class State { IDLE, RUNNING, CANCELLING }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility gesture service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() {
        cancelSwipe()
    }

    override fun onDestroy() {
        cancelSwipe()
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Swipe in display coordinates. Returns false when service is unavailable, input is invalid,
     * or another gesture is still running / being cancelled (satu gesture pada satu waktu).
     */
    fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) return false
        if (hypot((endX - startX).toDouble(), (endY - startY).toDouble()) < 2.0) return false
        // Jaga-jaga callback gesture tidak pernah datang (service di-kill dsb.): jangan macet selamanya.
        if (state.get() != State.IDLE && SystemClock.uptimeMillis() - lastStartMs > STUCK_TIMEOUT_MS) {
            Log.w(TAG, "state macet > ${STUCK_TIMEOUT_MS}ms, dipaksa IDLE")
            state.set(State.IDLE)
        }
        if (!state.compareAndSet(State.IDLE, State.RUNNING)) {
            Log.i(TAG, "swipe ditolak: gesture lain masih ${state.get()}")
            return false
        }
        lastStartMs = SystemClock.uptimeMillis()

        cancelRequested.set(false)
        val duration = durationMs.coerceIn(120L, 1200L)
        val accepted = try {
            dispatchSwipe(startX, startY, endX, endY, duration)
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGesture failed: ${e.message}")
            false
        }
        if (!accepted) state.set(State.IDLE)
        Log.i(TAG, "swipe (${startX.toInt()},${startY.toInt()})->(${endX.toInt()},${endY.toInt()}) ${duration}ms diterima=$accepted")
        return accepted
    }

    private fun dispatchSwipe(startX: Float, startY: Float, endX: Float, endY: Float, duration: Long): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Tahan 250 ms, lalu lanjutkan stroke dalam segmen pendek. Pause/Stop dapat mencegah
            // segmen berikutnya tanpa mengirim gesture pengganti ke game.
            val jitterX = startX + if (Random.nextBoolean()) 1f else -1f
            val jitterY = startY + if (Random.nextBoolean()) 1f else -1f
            val holdPath = Path().apply {
                moveTo(startX, startY)
                lineTo(jitterX, jitterY)
            }
            val first = GestureDescription.StrokeDescription(holdPath, 0L, HOLD_MS, true)
            val firstGesture = GestureDescription.Builder().addStroke(first).build()
            dispatchGesture(firstGesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cancelRequested.get() || state.get() != State.RUNNING) {
                        // Jari masih menempel (stroke belum dilepas): lepaskan di titik awal.
                        abortRelease(first, jitterX, jitterY, startX, startY)
                        return
                    }
                    val segmentCount = (duration / SEGMENT_DURATION_MS).toInt().coerceAtLeast(1)
                    dispatchContinuation(
                        previous = first,
                        originX = jitterX,
                        originY = jitterY,
                        fromX = jitterX,
                        fromY = jitterY,
                        endX = endX,
                        endY = endY,
                        totalDuration = duration,
                        segmentIndex = 0,
                        segmentCount = segmentCount
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    finishGesture()
                }
            }, null)
        } else {
            // Android 7.x tidak mendukung continueStroke(); gesture aktif hanya dapat dibiarkan
            // selesai secara alami karena tidak ada API cancel tanpa mengirim gesture lain.
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, duration + 250L))
                .build()
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    finishGesture()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    finishGesture()
                }
            }, null)
        }
    }

    /** Dispatch one short continuation segment; each callback is a cancellation checkpoint. */
    private fun dispatchContinuation(
        previous: GestureDescription.StrokeDescription,
        originX: Float,
        originY: Float,
        fromX: Float,
        fromY: Float,
        endX: Float,
        endY: Float,
        totalDuration: Long,
        segmentIndex: Int,
        segmentCount: Int
    ) {
        if (cancelRequested.get() || state.get() != State.RUNNING) {
            // Pause/Stop di tengah tarikan: kembalikan stik ke titik awal lalu lepas (power 0, tidak menembak).
            abortRelease(previous, fromX, fromY, originX, originY)
            return
        }

        val nextIndex = segmentIndex + 1
        val fraction = nextIndex.toFloat() / segmentCount.toFloat()
        val nextX = if (nextIndex == segmentCount) endX else originX + (endX - originX) * fraction
        val nextY = if (nextIndex == segmentCount) endY else originY + (endY - originY) * fraction
        val midX = (fromX + nextX) * 0.5f + if (Random.nextBoolean()) 1f else -1f
        val midY = (fromY + nextY) * 0.5f + if (Random.nextBoolean()) 1f else -1f
        val path = Path().apply {
            moveTo(fromX, fromY)
            quadTo(midX, midY, nextX, nextY)
        }
        val segmentDuration = (totalDuration / segmentCount).coerceAtLeast(1L)
        val continued = previous.continueStroke(
            path,
            0L,
            segmentDuration,
            nextIndex < segmentCount
        )
        val gesture = GestureDescription.Builder().addStroke(continued).build()
        val accepted = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (nextIndex >= segmentCount) {
                        finishGesture()
                    } else {
                        dispatchContinuation(
                            previous = continued,
                            originX = originX,
                            originY = originY,
                            fromX = nextX,
                            fromY = nextY,
                            endX = endX,
                            endY = endY,
                            totalDuration = totalDuration,
                            segmentIndex = nextIndex,
                            segmentCount = segmentCount
                        )
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    finishGesture()
                }
            }, null)
        } catch (e: Exception) {
            Log.w(TAG, "continuation dispatch failed: ${e.message}")
            false
        }
        if (!accepted) {
            Log.w(TAG, "continuation ditolak; stik dilepas di titik awal")
            abortRelease(previous, fromX, fromY, originX, originY)
        }
    }

    /**
     * Akhiri stroke yang masih "menggantung" (willContinue = true) dengan menggeser kembali ke titik awal
     * lalu melepas. Tanpa ini jari virtual tertinggal menempel di layar. Ini kelanjutan stroke yang sama,
     * jadi tidak ada sentuhan baru yang masuk ke game.
     */
    private fun abortRelease(
        previous: GestureDescription.StrokeDescription,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float
    ) {
        val sameSpot = kotlin.math.abs(fromX - toX) < 0.5f && kotlin.math.abs(fromY - toY) < 0.5f
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(if (sameSpot) toX + 1f else toX, toY)
        }
        val accepted = try {
            val release = previous.continueStroke(path, 0L, ABORT_RELEASE_MS, false)
            dispatchGesture(
                GestureDescription.Builder().addStroke(release).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { finishGesture() }
                    override fun onCancelled(gestureDescription: GestureDescription?) { finishGesture() }
                },
                null
            )
        } catch (e: Exception) {
            Log.w(TAG, "abortRelease gagal: ${e.message}")
            false
        }
        if (!accepted) finishGesture()
    }

    /**
     * Minta pembatalan tanpa mengirim tap pengganti.
     *
     * AccessibilityService tidak punya cancelGesture(). Bendera ini dicek di setiap segmen (50 ms):
     * begitu terlihat, tarikan dihentikan dan stik dikembalikan ke titik awal lalu dilepas lewat
     * abortRelease(), jadi tidak ada sentuhan lain ke game dan jari virtual tidak tertinggal menempel.
     */
    fun cancelSwipe() {
        cancelRequested.set(true)
        while (true) {
            when (val current = state.get()) {
                State.IDLE -> return
                State.CANCELLING -> return
                State.RUNNING -> if (state.compareAndSet(current, State.CANCELLING)) return
            }
        }
    }

    private fun finishGesture() {
        state.set(State.IDLE)
        cancelRequested.set(false)
    }

    companion object {
        private const val TAG = "GestureExecutor"
        private const val SEGMENT_DURATION_MS = 50L
        private const val HOLD_MS = 150L            // jari menempel dulu sebelum bergerak
        private const val ABORT_RELEASE_MS = 80L
        private const val STUCK_TIMEOUT_MS = 4000L
        @Volatile private var lastStartMs = 0L

        @Volatile private var instance: GestureExecutor? = null
        private val state = AtomicReference(State.IDLE)
        private val cancelRequested = AtomicBoolean(false)

        fun isConnected(): Boolean = instance != null
        /** True selama ada gesture yang masih jalan atau sedang dibatalkan. */
        fun isBusy(): Boolean =
            state.get() != State.IDLE && SystemClock.uptimeMillis() - lastStartMs <= STUCK_TIMEOUT_MS
        fun swipeFromApp(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Boolean =
            instance?.swipe(startX, startY, endX, endY, durationMs) ?: false
        fun cancelFromApp() { instance?.cancelSwipe() }
    }
}
