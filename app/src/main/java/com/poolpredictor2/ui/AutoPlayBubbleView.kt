package com.poolpredictor2.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Floating controller untuk Auto Play.
 *
 * - Lingkaran utama 50dp: tap = Play/Pause (ikon berganti), geser = pindahkan bubble.
 * - Lepas setelah digeser: bubble otomatis menempel ke sisi kiri/kanan terdekat.
 * - Tombol Stop kecil (24dp) di pojok kanan bawah lingkaran.
 * - Window hanya seukuran bubble, dengan FLAG_NOT_FOCUSABLE + FLAG_NOT_TOUCH_MODAL, jadi tap di luar
 *   bubble tetap masuk ke game.
 *
 * Ikon digambar dengan Canvas (bukan karakter teks) supaya tampil sama di semua HP; karakter "▶" di
 * sebagian HP dirender sebagai emoji berwarna.
 *
 * Semua fungsi dipanggil dari main thread.
 */
class AutoPlayBubbleView(
    private val context: Context,
    private val windowManager: WindowManager,
    private val layoutType: Int,
    private val onPlayPause: (Boolean) -> Unit,
    private val onStop: () -> Unit,
    private val onTest: () -> Unit = {}
) {
    private enum class Glyph { PLAY, PAUSE, STOP, TEST }

    private val density = context.resources.displayMetrics.density
    private val circleSize = dp(50)
    private val stopSize = dp(24)
    private val windowSize = dp(58)          // 50dp lingkaran + sudut untuk tombol Stop
    private val edgeMargin = dp(4)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var root: FrameLayout? = null
    private var mainButton: GlyphView? = null
    private var params: WindowManager.LayoutParams? = null
    private var snapAnimator: ValueAnimator? = null
    private var isPlaying = true

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false

    private fun dp(value: Int) = (value * density).toInt()

    fun show() {
        if (root != null) return
        val frame = FrameLayout(context)

        val main = GlyphView(Glyph.PAUSE, 0xFF242424.toInt(), 0xFFFF5252.toInt()).apply {
            contentDescription = "Auto Play: Pause"
            setOnTouchListener { _, event -> onMainTouch(event) }
        }
        frame.addView(main, FrameLayout.LayoutParams(circleSize, circleSize, Gravity.TOP or Gravity.START))

        val stop = GlyphView(Glyph.STOP, 0xFFD32F2F.toInt(), 0xFFFFFFFF.toInt()).apply {
            contentDescription = "Auto Play: Stop"
            setOnClickListener { onStop() }
        }
        frame.addView(stop, FrameLayout.LayoutParams(stopSize, stopSize, Gravity.BOTTOM or Gravity.END))

        // Tombol "T": tes Accessibility Service (swipe kecil di tengah layar), tanpa menunggu deteksi.
        val test = GlyphView(Glyph.TEST, 0xFF1565C0.toInt(), 0xFFFFFFFF.toInt()).apply {
            contentDescription = "Auto Play: Test swipe"
            setOnClickListener { onTest() }
        }
        frame.addView(test, FrameLayout.LayoutParams(stopSize, stopSize, Gravity.TOP or Gravity.END))

        val lp = WindowManager.LayoutParams(
            windowSize, windowSize, layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = edgeMargin
            y = dp(180)
        }

        root = frame
        mainButton = main
        params = lp
        windowManager.addView(frame, lp)
    }

    /** Sinkronkan ikon dengan status Auto Play (true = jalan, ikon Pause; false = berhenti, ikon Play). */
    fun setPlaying(playing: Boolean) {
        isPlaying = playing
        applyGlyph()
    }

    /** Tempelkan lagi ke sisi terdekat (misal setelah layar diputar). */
    fun snapNow() = snapToNearestEdge()

    fun destroy() {
        snapAnimator?.cancel()
        snapAnimator = null
        root?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        root = null
        mainButton = null
        params = null
    }

    private fun applyGlyph() {
        mainButton?.let {
            it.glyph = if (isPlaying) Glyph.PAUSE else Glyph.PLAY
            it.contentDescription = if (isPlaying) "Auto Play: Pause" else "Auto Play: Play"
        }
    }

    private fun onMainTouch(event: MotionEvent): Boolean {
        val lp = params ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snapAnimator?.cancel()
                downRawX = event.rawX
                downRawY = event.rawY
                startX = lp.x
                startY = lp.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) dragging = true
                if (dragging) {
                    val (w, h) = screenSize()
                    lp.x = (startX + dx.toInt()).coerceIn(0, max(0, w - windowSize))
                    lp.y = (startY + dy.toInt()).coerceIn(0, max(0, h - windowSize))
                    applyLayout()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    snapToNearestEdge()
                } else {
                    isPlaying = !isPlaying
                    applyGlyph()
                    onPlayPause(isPlaying)
                }
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) snapToNearestEdge()
        }
        return true
    }

    private fun snapToNearestEdge() {
        val lp = params ?: return
        val (w, h) = screenSize()
        lp.y = lp.y.coerceIn(0, max(0, h - windowSize))
        val targetX = if (lp.x + windowSize / 2 < w / 2) edgeMargin else max(0, w - windowSize - edgeMargin)
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                lp.x = it.animatedValue as Int
                applyLayout()
            }
            start()
        }
    }

    private fun applyLayout() {
        val r = root ?: return
        val lp = params ?: return
        try { windowManager.updateViewLayout(r, lp) } catch (_: Exception) {}
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    /** Lingkaran berisi ikon Play / Pause / Stop yang digambar langsung. */
    private inner class GlyphView(
        initialGlyph: Glyph,
        private val fillColor: Int,
        private val strokeColor: Int
    ) : View(context) {

        var glyph: Glyph = initialGlyph
            set(value) {
                field = value
                invalidate()
            }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = fillColor }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
            color = strokeColor
        }
        private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFFFFFFFF.toInt() }
        private val path = Path()
        private val rect = RectF()
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = min(width, height) / 2f - ringPaint.strokeWidth / 2f
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            val u = r * 0.45f
            when (glyph) {
                Glyph.PLAY -> {
                    path.reset()
                    path.moveTo(cx - u * 0.6f, cy - u)
                    path.lineTo(cx - u * 0.6f, cy + u)
                    path.lineTo(cx + u, cy)
                    path.close()
                    canvas.drawPath(path, inkPaint)
                }
                Glyph.PAUSE -> {
                    rect.set(cx - u * 0.75f, cy - u, cx - u * 0.25f, cy + u)
                    canvas.drawRoundRect(rect, u * 0.12f, u * 0.12f, inkPaint)
                    rect.set(cx + u * 0.25f, cy - u, cx + u * 0.75f, cy + u)
                    canvas.drawRoundRect(rect, u * 0.12f, u * 0.12f, inkPaint)
                }
                Glyph.STOP -> {
                    rect.set(cx - u * 0.8f, cy - u * 0.8f, cx + u * 0.8f, cy + u * 0.8f)
                    canvas.drawRect(rect, inkPaint)
                }
                Glyph.TEST -> {
                    textPaint.textSize = r * 1.15f
                    val fm = textPaint.fontMetrics
                    canvas.drawText("T", cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
                }
            }
        }
    }
}
