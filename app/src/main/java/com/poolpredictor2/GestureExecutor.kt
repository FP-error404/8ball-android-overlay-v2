package com.poolpredictor2

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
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
        if (!state.compareAndSet(State.IDLE, State.RUNNING)) return false

        cancelRequested.set(false)
        val duration = durationMs.coerceIn(120L, 1200L)
        val accepted = try {
            dispatchSwipe(startX, startY, endX, endY, duration)
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGesture failed: ${e.message}")
            false
        }
        if (!accepted) state.set(State.IDLE)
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
            val first = GestureDescription.StrokeDescription(holdPath, 0L, 250L, true)
            val firstGesture = GestureDescription.Builder().addStroke(first).build()
            dispatchGesture(firstGesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cancelRequested.get() || state.get() != State.RUNNING) {
                        finishGesture()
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
            finishGesture()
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
        if (!accepted) finishGesture()
    }

    /**
     * Minta pembatalan tanpa mengirim gesture pengganti.
     *
     * Batasan Android: AccessibilityService tidak menyediakan cancelGesture(). Karena itu gesture
     * yang sudah diterima sistem tidak bisa dipotong secara sinkron tanpa mengirim gesture lain
     * (yang justru dapat menjadi sentuhan ke game). State CANCELLING mencegah continuation/tahap
     * berikutnya dikirim. Stroke yang sedang diserahkan ke Android dibiarkan diselesaikan/dibatalkan
     * oleh sistem; callback kemudian mengembalikan state ke IDLE.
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

        @Volatile private var instance: GestureExecutor? = null
        private val state = AtomicReference(State.IDLE)
        private val cancelRequested = AtomicBoolean(false)

        fun isConnected(): Boolean = instance != null
        /** True selama ada gesture yang masih jalan atau sedang dibatalkan. */
        fun isBusy(): Boolean = state.get() != State.IDLE
        fun swipeFromApp(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Boolean =
            instance?.swipe(startX, startY, endX, endY, durationMs) ?: false
        fun cancelFromApp() { instance?.cancelSwipe() }
    }
}
