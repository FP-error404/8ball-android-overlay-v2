package com.poolpredictor2.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.poolpredictor2.ThemeManager
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Ringkasan status yang ditampilkan di menu dan HUD mini. */
data class MenuStatus(
    val fpsText: String,
    val tableText: String,
    val cueText: String,
    val angleText: String,
    val tableOk: Boolean,
    val cueOk: Boolean
)

class OverlayMenu(
    private val context: Context,
    private val windowManager: WindowManager,
    private val layoutType: Int,
    private var theme: ThemeManager.OverlayTheme, // Diubah jadi var agar bisa refresh tema
    private val onRedraw: () -> Unit,
    private val onClose: () -> Unit,
    private val onSaveFrame: () -> Unit = {},
    private val onAutoPlayChanged: (Boolean) -> Unit = {}
) {

    private val handler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private var scale = OverlaySettings.overlayScale

    // --- #11 THEME PICKER SUPPORT (Lokal, tanpa ubah constructor) ---
    private val localThemeManager = ThemeManager(context)

    private var expanded = false
    private var currentTab = 0
    private var captureMessage = ""
    private var lastStatus: MenuStatus? = null
    private var debugExpanded = false

    private lateinit var root: MenuRoot
    private lateinit var params: WindowManager.LayoutParams

    private var bubbleBox: View? = null
    private var bubbleView: FrameLayout? = null
    private var miniText: TextView? = null
    private var statusDot: GradientDrawable? = null
    private var menuView: HorrorPanelLayout? = null
    private var contentList: LinearLayout? = null
    private var tabViews: List<LinearLayout> = emptyList()
    private var statusLine1: TextView? = null
    private var statusLine2: TextView? = null
    private var statusLine3: TextView? = null
    private var tableFound: Boolean = false

    // --- ANIMATOR FIELDS ---
    private var tableBlinkAnimator: ValueAnimator? = null
    private var bloodPulseAnimator: ValueAnimator? = null
    private var bubbleIdleAnimator: ValueAnimator? = null // #8
    private val lockedBadges = mutableListOf<LockedBloodBadge>()

    // Palet diambil langsung dari theme
    private val abyssBlack get() = theme.background
    private val driedBlood get() = theme.border
    private val deepBlood get() = theme.accent
    private val freshBlood get() = theme.highlight
    private val bloodEmber get() = theme.glow
    private val offTrack get() = theme.trackOff
    private val okGreen get() = theme.success
    private val warnYellow get() = theme.warning

    private val collapseRunnable = Runnable { if (expanded) collapse() }

    fun show() {
        root = MenuRoot(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_BUBBLE_X, (8 * density).toInt())
            y = prefs.getInt(KEY_BUBBLE_Y, (60 * density).toInt())
        }
        build()
        startAnimations()
        windowManager.addView(root, params)
    }

    fun setMenuVisible(visible: Boolean) {
        if (!::root.isInitialized) return
        // Menu muncul lagi (misal setelah Stop di Floating Bubble): bangun ulang tab Fitur supaya
        // switch Auto Play kembali OFF, bukan tetap ON padahal bot sudah mati.
        if (visible && root.visibility != View.VISIBLE && currentTab == 0) fillContent()
        root.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        tableBlinkAnimator?.cancel()
        bloodPulseAnimator?.cancel()
        bubbleIdleAnimator?.cancel() // #8
        lockedBadges.forEach { it.stopPulse() }
        lockedBadges.clear()
        if (::root.isInitialized) {
            try { windowManager.removeView(root) } catch (_: Exception) {}
        }
    }

    fun updateStatus(status: MenuStatus) {
        lastStatus = status
        applyStatus()
    }

    fun setCaptureMessage(text: String) {
        captureMessage = text
        applyStatus()
        if (text.isNotEmpty()) flashCaptureMessage(text)
    }

    private fun applyStatus() {
        val s = lastStatus ?: return
        tableFound = s.tableOk

        if (debugExpanded) {
            statusLine1?.text = "FPS: ${s.fpsText}   |   Meja: ${s.tableText}"
            statusLine2?.visibility = View.VISIBLE
            statusLine3?.visibility = View.VISIBLE
            statusLine2?.text = "Bola putih: ${s.cueText}   |   Sudut: ${s.angleText}"
            statusLine3?.text = if (captureMessage.isNotEmpty()) captureMessage else "Capture: 540x1200 | rot 0° | Mode: Offline"
        } else {
            statusLine1?.text = "FPS: ${s.fpsText} | Meja: ${s.tableText} | Bola putih: ${s.cueText}"
            statusLine2?.visibility = View.GONE
            statusLine3?.visibility = View.GONE
        }

        if (tableFound) {
            statusLine1?.alpha = 1f
            statusLine1?.setTextColor(okGreen)
        } else {
            statusLine1?.setTextColor(bloodEmber)
        }

        val dotColor = when {
            !s.tableOk -> freshBlood
            !s.cueOk -> warnYellow
            else -> okGreen
        }
        statusDot?.setColor(dotColor)

        miniText?.apply {
            text = "${s.fpsText} fps\n" +
                "${if (s.tableOk) "Meja ✓" else "Meja ?"} · ${if (s.cueOk) "Bola ✓" else "Bola ?"}\n" +
                s.angleText
            visibility = if (OverlaySettings.infoHud && !expanded) View.VISIBLE else View.GONE
        }
    }

    private fun startAnimations() {
        if (tableBlinkAnimator == null) {
            tableBlinkAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = theme.blinkDurationMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    val phase = anim.animatedValue as Float
                    if (!tableFound) {
                        val pulse = 0.30f + 0.70f * ((sin(phase * Math.PI * 2.0) + 1.0) * 0.5).toFloat()
                        statusLine1?.alpha = pulse
                        statusLine1?.setTextColor(bloodEmber)
                    } else {
                        statusLine1?.alpha = 1f
                        statusLine1?.setTextColor(okGreen)
                    }
                }
                start()
            }
        }
        if (bloodPulseAnimator == null) {
            bloodPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = theme.pulseDurationMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val wave = ((sin(t * Math.PI * 2.0) + 1.0) * 0.5).toFloat()
                    menuView?.setBloodPulse(wave)
                }
                start()
            }
        }
        // #8 Idle Breathing Animation
        if (bubbleIdleAnimator == null) {
            bubbleIdleAnimator = ValueAnimator.ofFloat(1f, 1.06f).apply {
                duration = theme.pulseDurationMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener { anim ->
                    if (!expanded && bubbleView?.visibility == View.VISIBLE) {
                        val s = anim.animatedValue as Float
                        bubbleView?.scaleX = s
                        bubbleView?.scaleY = s
                    }
                }
                start()
            }
        }
        lockedBadges.forEach { it.startPulse() }
        if (!expanded) pauseAnimators()
    }

    private fun pauseAnimators() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) return
        try { bloodPulseAnimator?.pause() } catch (_: Exception) {}
        try { tableBlinkAnimator?.pause() } catch (_: Exception) {}
        try { bubbleIdleAnimator?.pause() } catch (_: Exception) {}
    }

    private fun resumeAnimators() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) return
        try { bloodPulseAnimator?.resume() } catch (_: Exception) {}
        try { tableBlinkAnimator?.resume() } catch (_: Exception) {}
        try { bubbleIdleAnimator?.resume() } catch (_: Exception) {}
    }

    private fun haptic(ms: Long = 15L) {
        try {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(ms)
            }
        } catch (_: Exception) {}
    }

    private fun saveBubblePosition() {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BUBBLE_X, params.x)
                .putInt(KEY_BUBBLE_Y, params.y)
                .apply()
        } catch (_: Exception) {}
    }

    private fun snapBubbleToEdge() {
        if (root.width <= 0) return
        val (sw, _) = screenSize()
        if (sw <= 0) return
        val center = params.x + root.width / 2
        val targetX = if (center < sw / 2) dp(4f) else sw - root.width - dp(4f)
        if (targetX == params.x) return
        ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    saveBubblePosition()
                    haptic(10L)
                }
            })
            start()
        }
    }

    private fun flashCaptureMessage(msg: String) {
        if (msg.isEmpty() || !::root.isInitialized) return
        try {
            val flashBg = Color.argb(
                0xCC, Color.red(theme.panelSecondary), Color.green(theme.panelSecondary), Color.blue(theme.panelSecondary)
            )
            val tv = TextView(context).apply {
                text = msg
                textSize = 10f * scale
                setTextColor(theme.textPrimary)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                background = GradientDrawable().apply {
                    setColor(flashBg)
                    cornerRadius = dp(8f).toFloat()
                }
            }
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            lp.topMargin = dp(8f)
            root.addView(tv, lp)
            tv.alpha = 1f
            tv.animate().alpha(0f).setStartDelay(2500L).setDuration(400L)
                .withEndAction {
                    try { root.removeView(tv) } catch (_: Exception) {}
                    if (captureMessage == msg) {
                        captureMessage = ""
                        applyStatus()
                    }
                }.start()
        } catch (_: Exception) {}
    }

    private fun dp(v: Float): Int = (v * density * scale + 0.5f).toInt().coerceAtLeast(1)

    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    private fun build() {
        lockedBadges.forEach { it.stopPulse() }
        lockedBadges.clear()
        root.removeAllViews()
        root.addView(buildBubble())
        root.addView(buildMenu())
        applyVisibility()
        applyStatus()
    }

    private fun applyVisibility() {
        bubbleBox?.visibility = if (expanded) View.GONE else View.VISIBLE
        menuView?.visibility = if (expanded) View.VISIBLE else View.GONE
        miniText?.visibility = if (OverlaySettings.infoHud && !expanded) View.VISIBLE else View.GONE
        if (expanded) {
            resumeAnimators()
            try { bubbleIdleAnimator?.pause() } catch (_: Exception) {}
        } else {
            pauseAnimators()
            try { bubbleIdleAnimator?.resume() } catch (_: Exception) {}
        }
    }

    private fun buildBubble(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val bubble = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(abyssBlack)
                setStroke(dp(2f), freshBlood)
            }
        }
        bubbleView = bubble // Assign untuk animasi #8

        val logo = logoView(paddingDp = 5f)
        bubble.addView(logo, FrameLayout.LayoutParams(dp(50f), dp(50f)))

        val dot = View(context)
        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(freshBlood)
            setStroke(dp(1.5f), abyssBlack)
        }
        dot.background = dotDrawable
        statusDot = dotDrawable
        bubble.addView(dot, FrameLayout.LayoutParams(dp(14f), dp(14f), Gravity.BOTTOM or Gravity.END))

        val miniBg = Color.argb(225, Color.red(theme.panel), Color.green(theme.panel), Color.blue(theme.panel))
        val mini = TextView(context).apply {
            setTextColor(theme.textPrimary)
            textSize = 10f * scale
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = rounded(miniBg, 8f, deepBlood, 1f)
            text = "—"
        }
        miniText = mini

        box.addView(bubble, LinearLayout.LayoutParams(dp(50f), dp(50f)))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.leftMargin = dp(6f)
        box.addView(mini, lp)

        attachDragAndTap(bubble, onTap = { expand() })
        bubbleBox = box
        return box
    }

    private fun buildMenu(): View {
        val cornerR = dp(14f).toFloat()
        val topClipR = dp(12.5f).toFloat()
        val menu = HorrorPanelLayout(context, cornerR).apply {
            orientation = LinearLayout.VERTICAL
            val edge = dp(1.8f)
            setPadding(edge, edge, edge, edge)
        }

        val minBtn = circleButton("—", sizeDp = 28f, textSp = 12f) { collapse() }
        val closeBtn = circleButton("✕", sizeDp = 35f, textSp = 15.5f) { onClose() }

        val bannerDrawable = loadDrawable("banner_fp.png")
        val headerView: View
        if (bannerDrawable != null) {
            val frame = FrameLayout(context).apply {
                setBackgroundColor(abyssBlack)
                clipToOutline = true
                outlineProvider = topRoundedOutline(topClipR)
            }
            val iw = bannerDrawable.intrinsicWidth
            val ih = bannerDrawable.intrinsicHeight
            val bannerHeight = if (iw > 0 && ih > 0) {
                val ratio = ih.toFloat() / iw.toFloat()
                (dp(330f) * ratio).toInt().coerceIn(dp(96f), dp(155f))
            } else {
                dp(108f)
            }
            val banner = ImageView(context).apply {
                setImageDrawable(bannerDrawable)
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                clipToOutline = true
                outlineProvider = topRoundedOutline(topClipR)
            }
            frame.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bannerHeight))

            val vignette = View(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.argb(120, Color.red(abyssBlack), Color.green(abyssBlack), Color.blue(abyssBlack)),
                        abyssBlack
                    )
                )
            }
            frame.addView(vignette, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24f), Gravity.BOTTOM))

            val buttons = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            buttons.addView(minBtn, LinearLayout.LayoutParams(dp(28f), dp(28f)))
            val clp = LinearLayout.LayoutParams(dp(35f), dp(35f))
            clp.leftMargin = dp(6f)
            buttons.addView(closeBtn, clp)
            val blp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
            )
            blp.topMargin = dp(6f)
            blp.rightMargin = dp(6f)
            frame.addView(buttons, blp)
            attachDragOnly(frame, snapOnDrag = false)
            headerView = frame
        } else {
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10f), dp(8f), dp(10f), dp(2f))
                clipToOutline = true
                outlineProvider = topRoundedOutline(topClipR)
            }
            header.addView(logoView(paddingDp = 0f), LinearLayout.LayoutParams(dp(30f), dp(30f)))
            val tlp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            tlp.leftMargin = dp(8f)
            header.addView(captionText(centered = false), tlp)
            header.addView(minBtn, LinearLayout.LayoutParams(dp(28f), dp(28f)))
            val clp = LinearLayout.LayoutParams(dp(35f), dp(35f))
            clp.leftMargin = dp(6f)
            header.addView(closeBtn, clp)
            attachDragOnly(header, snapOnDrag = false)
            headerView = header
        }
        menu.addView(headerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (bannerDrawable != null) {
            menu.addView(captionText(centered = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(2f), dp(10f), dp(8f))
        }
        menu.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labels = listOf("Aiming", "Power & Spin", "HUD & Overlay")
        tabViews = labels.mapIndexed { index, label ->
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
                val icon = TabIconView(context, index, active = (index == currentTab))
                val tv = TextView(context).apply {
                    text = label
                    textSize = 10.5f * scale
                    setTypeface(typeface, Typeface.BOLD)
                }
                val ilp = LinearLayout.LayoutParams(dp(13f), dp(13f))
                ilp.rightMargin = dp(4f)
                addView(icon, ilp)
                addView(tv)
                setOnClickListener {
                    if (currentTab != index) haptic(10L)
                    currentTab = index
                    refreshTabs()
                    fillContent()
                }
            }
        }
        tabViews.forEach { tab ->
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.rightMargin = dp(4f)
            tabs.addView(tab, lp)
        }
        val tabsLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tabsLp.topMargin = dp(6f)
        body.addView(tabs, tabsLp)

        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        contentList = list
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        val (_, screenH) = screenSize()
        val contentH = max(dp(90f), min(dp(195f), screenH - dp(265f)))
        val slp = LinearLayout.LayoutParams(dp(330f), contentH)
        slp.topMargin = dp(6f)
        body.addView(scroll, slp)

        val statusBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.panel, 8f, deepBlood, 1.2f)
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            setOnClickListener {
                debugExpanded = !debugExpanded
                applyStatus()
            }
        }
        statusLine1 = statusLine(statusBox)
        statusLine2 = statusLine(statusBox)
        statusLine3 = statusLine(statusBox)
        val stLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        stLp.topMargin = dp(6f)
        body.addView(statusBox, stLp)

        menuView = menu
        refreshTabs()
        fillContent()
        return menu
    }

    private fun loadDrawable(fileName: String): Drawable? =
        try {
            context.assets.open(fileName).use { input ->
                val bitmap = BitmapFactory.decodeStream(input)
                if (bitmap != null) BitmapDrawable(context.resources, bitmap) else null
            }
        } catch (_: Throwable) { null }

    private val ovalOutline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setOval(0, 0, view.width, view.height)
        }
    }

    private fun topRoundedOutline(radiusPx: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height + radiusPx.toInt(), radiusPx)
        }
    }

    private fun allRoundedOutline(radiusPx: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun logoView(paddingDp: Float): View {
        val d = loadDrawable("logo_fp.png") ?: return CrownView(context)
        return ImageView(context).apply {
            setImageDrawable(d)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(paddingDp)
            if (paddingDp > 0f) setPadding(pad, pad, pad, pad)
            clipToOutline = true
            outlineProvider = ovalOutline
        }
    }

    private fun captionText(centered: Boolean): View {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (centered) Gravity.CENTER_HORIZONTAL else Gravity.START
            setPadding(dp(8f), dp(2f), dp(8f), dp(4f))
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        val editionView = TextView(context).apply {
            text = "FP-error404 • ${theme.name.uppercase()} EDITION"
            setTextColor(bloodEmber)
            textSize = 10.5f * scale
            letterSpacing = 0.06f
            setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(dp(7f).toFloat(), 0f, 0f, freshBlood)
            if (centered) gravity = Gravity.CENTER
        }

        col.addView(editionView)
        return col
    }

    private fun statusLine(parent: LinearLayout): TextView {
        val tv = TextView(context).apply {
            setTextColor(okGreen)
            textSize = 10f * scale
            text = "—"
        }
        parent.addView(tv)
        return tv
    }

    private fun circleButton(label: String, sizeDp: Float, textSp: Float, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(theme.textPrimary)
            textSize = textSp * scale
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(theme.panel)
                setStroke(dp(1.6f), freshBlood)
            }
            minimumWidth = dp(sizeDp)
            minimumHeight = dp(sizeDp)
            setOnClickListener { onClick() }
        }

    private fun refreshTabs() {
        tabViews.forEachIndexed { i, tab ->
            val active = (i == currentTab)
            if (active) {
                tab.background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(freshBlood, deepBlood)
                ).apply {
                    cornerRadius = dp(16f).toFloat()
                    setStroke(dp(1f), bloodEmber)
                }
            } else {
                tab.background = rounded(theme.panel, 16f, driedBlood, 1f)
            }
            for (c in 0 until tab.childCount) {
                val child = tab.getChildAt(c)
                if (child is TextView) {
                    child.setTextColor(if (active) theme.textPrimary else theme.textSecondary)
                } else if (child is TabIconView) {
                    child.setActive(active) // #9
                }
            }
        }
    }

    private fun fillContent() {
        lockedBadges.forEach { it.stopPulse() }
        lockedBadges.clear()
        val list = contentList ?: return
        list.removeAllViews()
        when (currentTab) {
            0 -> {
                list.addView(toggleRow("Auto Play", "Tampilkan kontrol Floating Bubble", false) {
                    onAutoPlayChanged(it)
                })
                list.addView(toggleRow("Long Line / Full Guideline", "Garis dari bola putih", OverlaySettings.longGuideline) {
                    OverlaySettings.longGuideline = it; onRedraw()
                })
                list.addView(toggleRow("Lingkaran Ghost", "Gambar lingkaran transparan ghost ball (mati = lebih bersih)", OverlaySettings.ghostCircle) {
                    OverlaySettings.ghostCircle = it; onRedraw()
                })
                list.addView(toggleRow("Ghost Ball / Prediction", "Garis bola target & penanda ujungnya", OverlaySettings.ghostBall) {
                    OverlaySettings.ghostBall = it; onRedraw()
                })
                list.addView(toggleRow("Best Shot Solver", "Gambar rekomendasi tembakan terbaik (garis emas)", OverlaySettings.bestShot) {
                    OverlaySettings.bestShot = it; onRedraw()
                })
                list.addView(actionRow(
                    "Kelompok Bola Saya",
                    "Dipakai aturan & planner: bebas / solid 1-7 / stripe 9-15",
                    arrayOf("BEBAS", "SOLID", "STRIPE")[OverlaySettings.playerGroup.coerceIn(0, 2)]
                ) {
                    OverlaySettings.playerGroup = (OverlaySettings.playerGroup + 1) % 3
                    onRedraw()
                    fillContent()
                })
                list.addView(toggleRow("Auto Aim (eksperimen)", "Auto Play memutar bidikan ke rekomendasi sebelum menembak", OverlaySettings.autoAim) {
                    OverlaySettings.autoAim = it
                })
                list.addView(toggleRow("Power Otomatis", "Bot menghitung power dari jarak & sudut potong (slider Cue Power diabaikan)", OverlaySettings.autoPower) {
                    OverlaySettings.autoPower = it
                })
                list.addView(toggleRow("Detektor Bola Hough (baru)", "Deteksi lingkaran radius tetap, bola berhimpitan tetap terbaca; mati = detektor lama", OverlaySettings.houghDetector) {
                    OverlaySettings.houghDetector = it; onRedraw()
                })
                list.addView(toggleRow("Deteksi Bola Longgar", "Bola tetap terbaca meski stik tidak mengarah ke bola (bisa menambah deteksi palsu)", OverlaySettings.relaxBallDetection) {
                    OverlaySettings.relaxBallDetection = it; onRedraw()
                })
                list.addView(sliderRow("Kekuatan Otomatis", "Naikkan kalau tembakan kurang kuat, turunkan kalau terlalu kuat", 50, 150, (OverlaySettings.powerScale * 100).toInt(), { "$it%" }, {
                    OverlaySettings.powerScale = it / 100f
                }))
                list.addView(lockedRow("Bank Shot Solver", "Hitung pantulan ke dinding meja"))
                list.addView(lockedRow("Scratch Warning", "Peringatan jika berpotensi foul"))
                list.addView(lockedRow("Combo & Carom Chain", "Urutan bola beruntun"))
                list.addView(lockedRow("Cue Ball Leave Marker", "Posisi bola putih setelah tembakan"))
            }
            1 -> {
                list.addView(sliderRow("Cue Power", "Kekuatan stik (simulasi)", 5, 100, (OverlaySettings.cuePower * 100).toInt(), { "$it%" }, {
                    OverlaySettings.cuePower = it / 100f; onRedraw()
                }))
                list.addView(sliderRow("Sudut Manual", "Dipakai jika stik tidak terlihat", 0, 360, (OverlaySettings.manualAngleDeg + 180f).toInt(), { "${it - 180}°" }, {
                    OverlaySettings.manualAngleDeg = it - 180f; onRedraw()
                }))
                list.addView(sliderRow("Aim Speed", "Kecepatan sudut mengikuti stik", 20, 100, (OverlaySettings.aimSpeed * 100).toInt(), { "$it%" }, {
                    OverlaySettings.aimSpeed = it / 100f
                }))
                list.addView(sectionDivider("AUTO PLAY: POSISI BAR POWER"))
                list.addView(toggleRow("Tampilkan Titik Bar Power", "Penanda awal & akhir tarikan di layar (matikan saat main)", OverlaySettings.showPowerBarMarkers) {
                    OverlaySettings.showPowerBarMarkers = it; onRedraw()
                })
                list.addView(sliderRow("Bar Power X", "Posisi mendatar bar power (dari kiri layar)", 0, 400, (OverlaySettings.powerBarX * 1000).toInt(), { "%.1f%%".format(it / 10f) }, {
                    OverlaySettings.powerBarX = it / 1000f; onRedraw()
                }))
                list.addView(sliderRow("Bar Power Y Awal", "Titik pegangan stik (atas bar), dari atas layar", 100, 900, (OverlaySettings.powerBarStartY * 1000).toInt(), { "%.1f%%".format(it / 10f) }, {
                    OverlaySettings.powerBarStartY = it / 1000f; onRedraw()
                }))
                list.addView(sliderRow("Bar Power Y Penuh", "Titik tarik untuk power 100% (bawah bar)", 100, 950, (OverlaySettings.powerBarFullY * 1000).toInt(), { "%.1f%%".format(it / 10f) }, {
                    OverlaySettings.powerBarFullY = it / 1000f; onRedraw()
                }))
                list.addView(toggleRow("Hanya Tembak Jika Masuk Poket", "Auto Play menunggu prediksi bola target masuk poket", OverlaySettings.autoPlayPocketOnly) {
                    OverlaySettings.autoPlayPocketOnly = it
                })
                list.addView(lockedRow("Swerve (Spin)", "Atur spin bola putih"))
                list.addView(lockedRow("Throw / Contact Deviation", "Pergeseran kontak"))
                list.addView(lockedRow("Prediction Depth", "Kedalaman perhitungan pantulan"))
            }
            else -> {
                list.addView(toggleRow("Info HUD", "Ringkasan status di samping bubble", OverlaySettings.infoHud) {
                    OverlaySettings.infoHud = it; applyVisibility(); applyStatus()
                })
                list.addView(toggleRow("Sembunyikan Overlay", "Sembunyikan garis & penanda (deteksi tetap jalan)", OverlaySettings.overlayHidden) {
                    OverlaySettings.overlayHidden = it; onRedraw()
                })
                list.addView(toggleRow("Tutup Otomatis", "Menu menutup sendiri saat tidak disentuh", OverlaySettings.autoCollapse) {
                    OverlaySettings.autoCollapse = it
                })
                list.addView(toggleRow("Mode Diagnostik", "Jumlah bola, status stik & waktu deteksi di atas meja", OverlaySettings.diagnostics) {
                    OverlaySettings.diagnostics = it; onRedraw()
                })
                list.addView(actionRow("Simpan Frame", "Frame mentah + anotasi deteksi ke Galeri (1 detik setelah ditekan)", "SIMPAN") {
                    collapse()
                    onSaveFrame()
                })
                list.addView(sliderRow("Skala Overlay", "Ukuran bubble & menu", 80, 130, (OverlaySettings.overlayScale * 100).toInt(), { "$it%" }, {
                    OverlaySettings.overlayScale = it / 100f
                }, onStop = { rebuildForScale() }))

                // --- #11 THEME PICKER UI ---
                list.addView(sectionDivider("TEMA OVERLAY"))
                localThemeManager.listThemes().forEach { info ->
                    list.addView(themePickerRow(info, info.key == localThemeManager.getCurrentKey()) { key ->
                        if (localThemeManager.switchTheme(key)) {
                            haptic(20L)
                            theme = localThemeManager.currentTheme
                            val wasExpanded = expanded
                            build()
                            if (wasExpanded) {
                                expanded = true
                                applyVisibility()
                            }
                            onRedraw()
                        }
                    })
                }
            }
        }
        startAnimations()
    }

    private fun rowContainer(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
        background = rounded(theme.panelSecondary, 8f, theme.border, 1f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.bottomMargin = dp(4f) }
    }

    private fun titleBlock(title: String, subtitle: String, locked: Boolean): LinearLayout {
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(context).apply {
            text = title
            setTextColor(if (locked) theme.textDisabled else theme.textPrimary)
            textSize = 12f * scale
            if (!locked) setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(context).apply {
            text = subtitle
            setTextColor(if (locked) theme.textDisabled else theme.textSecondary)
            textSize = 9f * scale
        })
        return col
    }

    private fun toggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = rowContainer()
        row.addView(titleBlock(title, subtitle, false), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = SwitchView(context, checked, onChange)
        val slp = LinearLayout.LayoutParams(dp(48f), dp(26f))
        slp.leftMargin = dp(8f)
        row.addView(sw, slp)
        return row
    }

    private fun actionRow(title: String, subtitle: String, label: String, onClick: () -> Unit): View {
        val row = rowContainer()
        row.addView(titleBlock(title, subtitle, false), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = label
            setTextColor(theme.textPrimary)
            textSize = 10f * scale
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = rounded(deepBlood, 8f, freshBlood, 1f)
            setOnClickListener { onClick() }
        })
        return row
    }

    // --- #10 LOCKED SHAKE + HAPTIC ---
    private fun lockedRow(title: String, subtitle: String): View {
        val row = rowContainer()
        row.addView(titleBlock(title, subtitle, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val badge = LockedBloodBadge(context)
        lockedBadges.add(badge)
        row.addView(badge, LinearLayout.LayoutParams(dp(74f), dp(28f)))
        
        row.setOnClickListener {
            haptic(30L)
            ObjectAnimator.ofFloat(row, "translationX", 0f, 6f, -6f, 4f, -4f, 0f).apply {
                duration = 220L
                interpolator = DecelerateInterpolator()
                start()
            }
        }
        return row
    }

    private fun sliderRow(
        title: String, subtitle: String, minV: Int, maxV: Int, value: Int,
        format: (Int) -> String, onChange: (Int) -> Unit, onStop: (() -> Unit)? = null
    ): View {
        val row = rowContainer()
        row.orientation = LinearLayout.VERTICAL
        row.gravity = Gravity.START

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(titleBlock(title, subtitle, false), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valueText = TextView(context).apply {
            text = format(value)
            setTextColor(bloodEmber)
            textSize = 12f * scale
            setTypeface(typeface, Typeface.BOLD)
        }
        top.addView(valueText)
        row.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val bar = SeekBar(context).apply {
            this.max = maxV - minV
            progress = (value - minV).coerceIn(0, maxV - minV)
            progressTintList = ColorStateList.valueOf(freshBlood)
            thumbTintList = ColorStateList.valueOf(bloodEmber)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = progress + minV
                    valueText.text = format(v)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { onStop?.invoke() }
            })
        }
        row.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    // --- HELPER THEME PICKER ---
    private fun sectionDivider(title: String): View = TextView(context).apply {
        text = title
        setTextColor(theme.textSecondary)
        textSize = 9.5f * scale
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.08f
        setPadding(dp(4f), dp(10f), dp(4f), dp(4f))
    }

    private fun themePickerRow(info: ThemeManager.ThemeInfo, isActive: Boolean, onClick: (String) -> Unit): View {
        val row = rowContainer()
        val swatch = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(View(context).apply { background = rounded(info.accent, 3f) }, LinearLayout.LayoutParams(dp(14f), dp(14f)).also { it.rightMargin = dp(3f) })
            addView(View(context).apply { background = rounded(info.highlight, 3f) }, LinearLayout.LayoutParams(dp(14f), dp(14f)))
        }
        row.addView(swatch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.rightMargin = dp(10f) })

        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = info.name
            setTextColor(if (isActive) theme.highlight else theme.textPrimary)
            textSize = 12f * scale
            setTypeface(typeface, Typeface.BOLD)
        })
        if (info.description.isNotEmpty()) {
            titleCol.addView(TextView(context).apply {
                text = info.description
                setTextColor(theme.textSecondary)
                textSize = 9f * scale
            })
        }
        row.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (isActive) {
            row.addView(TextView(context).apply {
                text = "✓"
                setTextColor(theme.success)
                textSize = 14f * scale
                setTypeface(typeface, Typeface.BOLD)
            })
        }

        row.setOnClickListener { if (!isActive) onClick(info.key) }
        return row
    }

    private fun expand() {
        if (expanded) return
        expanded = true
        haptic()
        val menu = menuView
        val bubble = bubbleBox
        if (menu != null) {
            menu.visibility = View.VISIBLE
            menu.alpha = 0f
            menu.scaleX = 0.82f
            menu.scaleY = 0.82f
            menu.pivotX = 0f
            menu.pivotY = 0f
            menu.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240L).setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        if (bubble != null && bubble.visibility == View.VISIBLE) {
            bubble.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(160L).withEndAction { if (expanded) bubble.visibility = View.GONE }.start()
        }
        miniText?.visibility = View.GONE
        resumeAnimators()
        scheduleCollapse()
        applyStatus()
        root.post { clampToScreen() }
    }

    private fun collapse() {
        if (!expanded) return
        expanded = false
        haptic()
        handler.removeCallbacks(collapseRunnable)
        val menu = menuView
        val bubble = bubbleBox
        if (menu != null) {
            menu.animate().alpha(0f).scaleX(0.82f).scaleY(0.82f).setDuration(200L).withEndAction { if (!expanded) menu.visibility = View.GONE }.start()
        }
        if (bubble != null) {
            bubble.visibility = View.VISIBLE
            bubble.alpha = 0f
            bubble.scaleX = 0.6f
            bubble.scaleY = 0.6f
            bubble.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
        }
        miniText?.visibility = if (OverlaySettings.infoHud) View.VISIBLE else View.GONE
        pauseAnimators()
        applyStatus()
        root.post { clampToScreen() }
    }

    private fun scheduleCollapse() {
        handler.removeCallbacks(collapseRunnable)
        if (expanded && OverlaySettings.autoCollapse) {
            handler.postDelayed(collapseRunnable, AUTO_COLLAPSE_MS)
        }
    }

    private fun rebuildForScale() {
        val newScale = OverlaySettings.overlayScale
        if (newScale == scale) return
        scale = newScale
        build()
        startAnimations()
        try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
        root.post { clampToScreen() }
    }

    private fun clampToScreen() {
        val (sw, sh) = screenSize()
        val maxX = (sw - root.width).coerceAtLeast(0)
        val maxY = (sh - root.height).coerceAtLeast(0)
        val nx = params.x.coerceIn(0, maxX)
        val ny = params.y.coerceIn(0, maxY)
        if (nx != params.x || ny != params.y) {
            params.x = nx
            params.y = ny
            try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
        }
    }

    private fun attachDragAndTap(target: View, onTap: () -> Unit, snapOnDrag: Boolean = true) {
        val slop = 10f * density
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var moved = false
        target.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y; downX = e.rawX; downY = e.rawY; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt(); params.y = startY + dy.toInt()
                        try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        if (snapOnDrag) snapBubbleToEdge() else saveBubblePosition()
                    } else {
                        onTap()
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun attachDragOnly(target: View, snapOnDrag: Boolean = true) {
        attachDragAndTap(target, onTap = {}, snapOnDrag = snapOnDrag)
    }

    private inner class MenuRoot(ctx: Context) : FrameLayout(ctx) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            scheduleCollapse()
            return super.dispatchTouchEvent(ev)
        }
    }

    private inner class HorrorPanelLayout(ctx: Context, private val cornerRadiusPx: Float) : LinearLayout(ctx) {
        private val splatterPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f).toFloat()
        }
        private val panelBg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(theme.panelSecondary, abyssBlack, theme.panel)
        ).apply { cornerRadius = cornerRadiusPx }
        private var pulseWave = 0.5f

        init {
            setWillNotDraw(false)
            background = panelBg
            clipToOutline = true
            outlineProvider = allRoundedOutline(cornerRadiusPx)
        }

        fun setBloodPulse(wave: Float) {
            pulseWave = wave.coerceIn(0f, 1f)
            invalidate()
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val glowAlpha = (32 + (pulseWave * 44).toInt()).coerceIn(0, 255)
            val glowR = Color.red(theme.glow)
            val glowG = Color.green(theme.glow)
            val glowB = Color.blue(theme.glow)
            val accentR = Color.red(theme.accent)
            val accentG = Color.green(theme.accent)
            val accentB = Color.blue(theme.accent)

            splatterPaint.shader = RadialGradient(
                w * 0.92f, h * 0.08f, w * 0.48f,
                intArrayOf(Color.argb(glowAlpha, glowR, glowG, glowB), Color.TRANSPARENT), null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, splatterPaint)

            splatterPaint.shader = RadialGradient(
                w * 0.08f, h * 0.94f, w * 0.45f,
                intArrayOf(Color.argb((glowAlpha * 0.85f).toInt(), accentR, accentG, accentB), Color.TRANSPARENT), null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, splatterPaint)

            val strokeAlpha = (155 + (pulseWave * 100).toInt()).coerceIn(0, 255)
            borderPaint.color = Color.argb(strokeAlpha, Color.red(freshBlood), Color.green(freshBlood), Color.blue(freshBlood))
            val inset = borderPaint.strokeWidth * 0.5f
            canvas.drawRoundRect(inset, inset, w - inset, h - inset, cornerRadiusPx, cornerRadiusPx, borderPaint)
        }
    }

    private inner class SwitchView(ctx: Context, private var checked: Boolean, private val onChange: (Boolean) -> Unit) : View(ctx) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f).toFloat()
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            setOnClickListener {
                checked = !checked
                invalidate()
                haptic()
                onChange(checked)
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(dp(48f), dp(26f))
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (checked) {
                trackPaint.shader = LinearGradient(0f, 0f, w, h, intArrayOf(deepBlood, freshBlood), null, Shader.TileMode.CLAMP)
                trackPaint.setShadowLayer(dp(7f).toFloat(), 0f, 0f, freshBlood)
                borderPaint.color = bloodEmber
                knobPaint.color = theme.textPrimary
            } else {
                trackPaint.shader = null
                trackPaint.clearShadowLayer()
                trackPaint.color = offTrack
                borderPaint.color = driedBlood
                knobPaint.color = theme.textDisabled
            }
            canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, h / 2f, h / 2f, trackPaint)
            canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, h / 2f, h / 2f, borderPaint)

            val r = h / 2f - dp(3f)
            val cx = if (checked) w - h / 2f else h / 2f
            canvas.drawCircle(cx, h / 2f, r, knobPaint)
        }
    }

    // --- #9 TAB ICON CROSS-FADE ---
    private inner class TabIconView(ctx: Context, private val kind: Int, private var active: Boolean) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private var colorProgress = if (active) 1f else 0f
        private var animator: ValueAnimator? = null

        fun setActive(isActive: Boolean) {
            if (active == isActive) return
            active = isActive
            animator?.cancel()
            animator = ValueAnimator.ofFloat(colorProgress, if (isActive) 1f else 0f).apply {
                duration = 180L
                addUpdateListener {
                    colorProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun lerpColor(from: Int, to: Int, t: Float): Int {
            val r = (Color.red(from) * (1 - t) + Color.red(to) * t).toInt()
            val g = (Color.green(from) * (1 - t) + Color.green(to) * t).toInt()
            val b = (Color.blue(from) * (1 - t) + Color.blue(to) * t).toInt()
            return Color.rgb(r, g, b)
        }

        override fun onDraw(canvas: Canvas) {
            val s = min(width, height).toFloat()
            if (s <= 0f) return
            val cx = width / 2f
            val cy = height / 2f
            val r = s * 0.42f
            paint.color = lerpColor(theme.textSecondary, theme.textPrimary, colorProgress)

            when (kind) {
                0 -> {
                    paint.style = Paint.Style.STROKE
                    canvas.drawCircle(cx, cy, r * 0.82f, paint)
                    canvas.drawLine(cx - r, cy, cx + r, cy, paint)
                    canvas.drawLine(cx, cy - r, cx, cy + r, paint)
                }
                1 -> {
                    paint.style = Paint.Style.FILL
                    val path = Path().apply {
                        moveTo(cx + r * 0.25f, cy - r)
                        lineTo(cx - r * 0.65f, cy + r * 0.05f)
                        lineTo(cx - r * 0.05f, cy + r * 0.05f)
                        lineTo(cx - r * 0.25f, cy + r)
                        lineTo(cx + r * 0.65f, cy - r * 0.05f)
                        lineTo(cx + r * 0.05f, cy - r * 0.05f)
                        close()
                    }
                    canvas.drawPath(path, paint)
                }
                else -> {
                    paint.style = Paint.Style.STROKE
                    val path = Path().apply {
                        moveTo(cx - r, cy)
                        quadTo(cx, cy - r * 0.85f, cx + r, cy)
                        quadTo(cx, cy + r * 0.85f, cx - r, cy)
                    }
                    canvas.drawPath(path, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(cx, cy, r * 0.28f, paint)
                }
            }
        }
    }

    private inner class LockedBloodBadge(ctx: Context) : View(ctx) {
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bloodEmber
            textSize = 11f * scale
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            letterSpacing = 0.08f
            textAlign = Paint.Align.CENTER
        }
        private val dripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = freshBlood; style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = deepBlood; style = Paint.Style.STROKE; strokeWidth = dp(1.2f).toFloat() }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.panelSecondary; style = Paint.Style.FILL }

        private var pulseAnimator: ValueAnimator? = null
        private var pulseAlpha = 1f

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            textPaint.setShadowLayer(dp(6f).toFloat(), 0f, dp(1f).toFloat(), freshBlood)
        }

        fun startPulse() {
            if (pulseAnimator != null) return
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    pulseAlpha = 0.45f + 0.55f * ((sin(t * Math.PI * 2.0) + 1.0) * 0.5).toFloat()
                    invalidate()
                }
                start()
            }
        }

        fun stopPulse() {
            pulseAnimator?.cancel()
            pulseAnimator = null
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val boxBottom = h - dp(5f).toFloat()
            canvas.drawRoundRect(0.5f, 0.5f, w - 0.5f, boxBottom, dp(6f).toFloat(), dp(6f).toFloat(), bgPaint)
            canvas.drawRoundRect(0.5f, 0.5f, w - 0.5f, boxBottom, dp(6f).toFloat(), dp(6f).toFloat(), borderPaint)

            val alphaInt = (pulseAlpha * 255f).toInt().coerceIn(90, 255)
            textPaint.alpha = alphaInt
            dripPaint.alpha = alphaInt

            val fm = textPaint.fontMetrics
            val baseY = boxBottom / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText("LOCKED", w / 2f, baseY, textPaint)

            val dripXs = floatArrayOf(w * 0.20f, w * 0.48f, w * 0.78f)
            val dripLens = floatArrayOf(dp(5.5f).toFloat(), dp(7.5f).toFloat(), dp(4.5f).toFloat())
            for (i in dripXs.indices) {
                val dx = dripXs[i]
                val dLen = dripLens[i] * (0.75f + 0.25f * pulseAlpha)
                val r = dp(1.7f).toFloat()
                canvas.drawRect(dx - r * 0.8f, boxBottom - 1f, dx + r * 0.8f, boxBottom + dLen, dripPaint)
                canvas.drawCircle(dx, boxBottom + dLen, r, dripPaint)
            }
        }
    }

    private inner class CrownView(ctx: Context) : View(ctx) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = freshBlood; style = Paint.Style.FILL }
        private val path = Path()

        init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

        override fun onDraw(canvas: Canvas) {
            val side = min(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom).toFloat()
            if (side <= 0f) return
            val ox = paddingLeft + (width - paddingLeft - paddingRight - side) / 2f
            val oy = paddingTop + (height - paddingTop - paddingBottom - side) / 2f
            fill.setShadowLayer(side * 0.12f, 0f, 0f, freshBlood)

            fun px(x: Float) = ox + x / 100f * side
            fun py(y: Float) = oy + y / 100f * side

            path.reset()
            path.moveTo(px(18f), py(72f))
            path.lineTo(px(10f), py(34f))
            path.lineTo(px(32f), py(52f))
            path.lineTo(px(50f), py(24f))
            path.lineTo(px(68f), py(52f))
            path.lineTo(px(90f), py(34f))
            path.lineTo(px(82f), py(72f))
            path.close()
            canvas.drawPath(path, fill)
            canvas.drawRoundRect(px(18f), py(77f), px(82f), py(87f), side * 0.04f, side * 0.04f, fill)
            canvas.drawCircle(px(10f), py(30f), side * 0.05f, fill)
            canvas.drawCircle(px(50f), py(20f), side * 0.05f, fill)
            canvas.drawCircle(px(90f), py(30f), side * 0.05f, fill)
        }
    }

    companion object {
        private const val AUTO_COLLAPSE_MS = 12000L
        private const val PREFS_NAME = "fp_overlay"
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"
    }
}
