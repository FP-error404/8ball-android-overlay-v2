package com.poolpredictor2.ui

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Floating controller for Auto Play.
 *
 * The 50dp main circle toggles Play/Pause. A small Stop control is attached
 * to its lower-right edge so all three actions remain usable without making
 * the bubble itself oversized.
 */
class AutoPlayBubbleView(
    private val context: Context,
    private val windowManager: WindowManager,
    private val layoutType: Int,
    private val onPlayPause: (Boolean) -> Unit,
    private val onStop: () -> Unit
) {
    private val density = context.resources.displayMetrics.density
    private val size = dp(50)
    private lateinit var root: FrameLayout
    private lateinit var playPause: TextView
    private lateinit var params: WindowManager.LayoutParams
    private var isPlaying = true
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false

    private fun dp(value: Int) = (value * density).toInt()

    fun show() {
        if (::root.isInitialized) return
        root = FrameLayout(context)
        playPause = TextView(context).apply {
            text = "Ⅱ"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = circle(0xFF242424.toInt(), 0xFFFF5252.toInt())
        }
        root.addView(playPause, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        val stop = TextView(context).apply {
            text = "■"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = circle(0xFFD32F2F.toInt(), 0xFFFFFFFF.toInt())
            setOnClickListener { onStop() }
        }
        root.addView(stop, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM or Gravity.END))
        params = WindowManager.LayoutParams(
            size, size, layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(180)
        }
        playPause.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > dp(5) || abs(dy) > dp(5)) dragging = true
                    if (dragging) {
                        params.x = (startX + dx).coerceAtLeast(0)
                        params.y = (startY + dy).coerceAtLeast(0)
                        try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        snapToNearestEdge()
                    } else {
                        isPlaying = !isPlaying
                        updateIcon()
                        onPlayPause(isPlaying)
                    }
                    true
                }
                else -> true
            }
        }
        windowManager.addView(root, params)
    }

    private fun snapToNearestEdge() {
        val metrics = context.resources.displayMetrics
        val maxX = (metrics.widthPixels - size).coerceAtLeast(0)
        params.x = if (params.x + size / 2 < metrics.widthPixels / 2) 0 else maxX
        params.y = params.y.coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
        try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
    }

    private fun updateIcon() {
        if (::playPause.isInitialized) playPause.text = if (isPlaying) "Ⅱ" else "▶"
    }

    fun setPlaying(playing: Boolean) {
        isPlaying = playing
        updateIcon()
    }

    fun destroy() {
        if (::root.isInitialized) {
            try { windowManager.removeView(root) } catch (_: Exception) {}
        }
    }

    private fun circle(color: Int, stroke: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke(dp(1), stroke)
    }
}
