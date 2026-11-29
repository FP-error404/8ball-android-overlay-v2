package com.poolpredictor2.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup
import android.view.WindowManager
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

/** Ringkasan status yang ditampilkan di menu dan HUD mini. */
data class MenuStatus(
    val fpsText: String,
    val tableText: String,
    val cueText: String,
    val angleText: String,
    val tableOk: Boolean,
    val cueOk: Boolean
)

/**
  * Bubble mahkota yang bisa diseret; diketuk untuk membuka menu bertema Blood Moon
  * dengan tiga tab (Aiming, Power & Spin, HUD & Overlay).
 *
  * Semua ada dalam SATU jendela overlay yang ukurannya mengikuti isi (WRAP_CONTENT),
  * jadi sentuhan di luar bubble/menu tetap tembus ke game.
  * Fitur yang belum tersedia ditampilkan terkunci dengan label "SEGERA".
 */
class OverlayMenu(
    private val context: Context,
    private val windowManager: WindowManager,
    private val layoutType: Int,
    private val theme: ThemeManager.OverlayTheme,
    private val onRedraw: () -> Unit,
    private val onClose: () -> Unit,
    private val onSaveFrame: () -> Unit = {}
) {

    private val handler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private var scale = OverlaySettings.overlayScale

    private var expanded = false
    private var currentTab = 0
    private var captureMessage = ""
    private var lastStatus: MenuStatus? = null

    private lateinit var root: MenuRoot
    private lateinit var params: WindowManager.LayoutParams

    private var bubbleBox: View? = null
    private var miniText: TextView? = null
    private var statusDot: GradientDrawable? = null
    private var menuView: View? = null
    private var contentList: LinearLayout? = null
    private var tabViews: List<TextView> = emptyList()
    private var statusLine1: TextView? = null
    private var statusLine2: TextView? = null
    private var statusLine3: TextView? = null

    private val disabledColor get() = theme.textDisabled
    private val offTrack get() = theme.trackOff
    private val okGreen get() = theme.success
    private val warnYellow get() = theme.warning

    private val collapseRunnable = Runnable { if (expanded) collapse() }

    // [STRIPPED 66 bytes] siklus hidup

    fun show() {
        root = MenuRoot(context)
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (8 * density).toInt()
            y = (60 * density).toInt()
        }
        build()
        windowManager.addView(root, params)
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        if (::root.isInitialized) {
            try { windowManager.removeView(root) } catch (_: Exception) {}
        }
    }

    // [STRIPPED 66 bytes] status

    fun updateStatus(status: MenuStatus) {
        lastStatus = status
        applyStatus()
    }

    fun setCaptureMessage(text: String) {
        captureMessage = text
        applyStatus()
    }

    private fun applyStatus() {
        val s = lastStatus ?: return
        statusLine1?.text = "FPS: ${s.fpsText}   |   Meja: ${s.tableText}"
        statusLine2?.text = "Bola putih: ${s.cueText}   |   Sudut: ${s.angleText}"
        statusLine3?.text = if (captureMessage.isNotEmpty()) captureMessage else "Mode: Offline"

        val color = when {
            !s.tableOk -> theme.highlight
            !s.cueOk -> warnYellow
            else -> okGreen
        }
        statusDot?.setColor(color)

        miniText?.apply {
            text = "${s.fpsText} fps\n" +
                "${if (s.tableOk) "Meja ✓" else "Meja ?"} · ${if (s.cueOk) "Bola ✓" else "Bola ?"}\n" +
                s.angleText
            visibility = if (OverlaySettings.infoHud && !expanded) View.VISIBLE else View.GONE
        }
    }

    // [STRIPPED 66 bytes] membangun UI

    private fun dp(v: Float): Int = (v * density * scale + 0.5f).toInt().coerceAtLeast(1)

    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val r = (Color.red(a) * (1 - t) + Color.red(b) * t).toInt()
        val g = (Color.green(a) * (1 - t) + Color.green(b) * t).toInt()
        val bl = (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt()
        return Color.rgb(r, g, bl)
    }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    private fun build() {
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
    }

    private fun buildBubble(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val bubble = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(theme.background)
                setStroke(dp(2f), theme.highlight)
            }
        }
        val logo = logoView(paddingDp = 5f)
        bubble.addView(logo, FrameLayout.LayoutParams(dp(50f), dp(50f)))

        val dot = View(context)
        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(theme.highlight)
            setStroke(dp(1.5f), theme.background)
        }
        dot.background = dotDrawable
        statusDot = dotDrawable
        bubble.addView(
            dot,
            FrameLayout.LayoutParams(dp(14f), dp(14f), Gravity.BOTTOM or Gravity.END)
        )

        val mini = TextView(context).apply {
            setTextColor(theme.textPrimary)
            textSize = 10f * scale
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = rounded(Color.argb(200, 11, 8, 10), 8f, theme.accent, 1f)
            text = "—"
        }
        miniText = mini

        box.addView(bubble, LinearLayout.LayoutParams(dp(50f), dp(50f)))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.leftMargin = dp(6f)
        box.addView(mini, lp)

        attachDragAndTap(bubble, onTap = { expand() })
        bubbleBox = box
        return box
    }

    private fun buildMenu(): View {
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(blend(theme.background, theme.highlight, 0.10f), theme.background)
            )
            bg.cornerRadius = dp(14f).toFloat()
            bg.setStroke(dp(1.5f), theme.highlight)
            background = bg
            val edge = dp(1.5f)
            setPadding(edge, edge, edge, edge)
        }

        val minBtn = circleButton("—") { collapse() }
        val closeBtn = circleButton("✕") { onClose() }

        val bannerDrawable = loadDrawable("banner_fp.png")
        val headerView: View
        if (bannerDrawable != null) {
            val frame = FrameLayout(context)
            val banner = ImageView(context).apply {
                setImageDrawable(bannerDrawable)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = topRoundedOutline(dp(12.5f).toFloat())
            }
            frame.addView(
                banner,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(90f))
            )
            val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            buttons.addView(minBtn, LinearLayout.LayoutParams(dp(26f), dp(26f)))
            val clp = LinearLayout.LayoutParams(dp(26f), dp(26f))
            clp.leftMargin = dp(5f)
            buttons.addView(closeBtn, clp)
            val blp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
            blp.topMargin = dp(6f)
            blp.rightMargin = dp(6f)
            frame.addView(buttons, blp)
            attachDragOnly(frame)
            headerView = frame
        } else {
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10f), dp(8f), dp(10f), dp(2f))
            }
            header.addView(logoView(paddingDp = 0f), LinearLayout.LayoutParams(dp(30f), dp(30f)))
            val tlp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            tlp.leftMargin = dp(8f)
            header.addView(captionText(centered = false), tlp)
            header.addView(minBtn, LinearLayout.LayoutParams(dp(28f), dp(28f)))
            val clp = LinearLayout.LayoutParams(dp(28f), dp(28f))
            clp.leftMargin = dp(6f)
            header.addView(closeBtn, clp)
            attachDragOnly(header)
            headerView = header
        }
        menu.addView(
            headerView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        if (bannerDrawable != null) {
            menu.addView(
                captionText(centered = true),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(2f), dp(10f), dp(8f))
        }
        menu.addView(
            body,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labels = listOf("Aiming", "Power & Spin", "HUD & Overlay")
        tabViews = labels.mapIndexed { index, label ->
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 11f * scale
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                setOnClickListener {
                    currentTab = index
                    refreshTabs()
                    fillContent()
                }
            }
        }
        tabViews.forEach { tv ->
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.rightMargin = dp(4f)
            tabs.addView(tv, lp)
        }
        val tabsLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        tabsLp.topMargin = dp(8f)
        body.addView(tabs, tabsLp)

        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        contentList = list
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        val (_, screenH) = screenSize()
        val contentH = max(dp(90f), min(dp(210f), screenH - dp(235f)))
        val slp = LinearLayout.LayoutParams(dp(330f), contentH)
        slp.topMargin = dp(6f)
        body.addView(scroll, slp)

        val statusBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.argb(190, 0, 0, 0), 8f, theme.accent, 1f)
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
        }
        statusLine1 = statusLine(statusBox)
        statusLine2 = statusLine(statusBox)
        statusLine3 = statusLine(statusBox)
        val stLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        stLp.topMargin = dp(6f)
        body.addView(statusBox, stLp)

        menuView = menu
        refreshTabs()
        fillContent()
        return menu
    }

    /** Muat gambar dari assets/ - gak lewat R.drawable, jadi gak peduli header PNG/JPG/WebP. */
    private fun loadDrawable(fileName: String): Drawable? =
        try {
            context.assets.open(fileName).use { input ->
                val bitmap = BitmapFactory.decodeStream(input)
                if (bitmap != null) BitmapDrawable(context.resources, bitmap) else null
            }
        } catch (e: Throwable) {
            null
        }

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

    /** Logo tengkorak FP-error404. Jika gambar gagal dimuat, kembali ke mahkota gambar-kode. */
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

    private fun captionText(centered: Boolean): TextView =
        TextView(context).apply {
            text = "FP-error404 - BLOOD MOON EDITION"
            setTextColor(theme.danger)
            textSize = 8f * scale
            setTypeface(typeface, Typeface.BOLD)
            if (centered) gravity = Gravity.CENTER
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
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

    private fun circleButton(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f * scale
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(blend(theme.background, theme.highlight, 0.15f))
                setStroke(dp(1.5f), theme.highlight)
            }
            setOnClickListener { onClick() }
        }

    private fun refreshTabs() {
        tabViews.forEachIndexed { i, tv ->
            if (i == currentTab) {
                tv.setTextColor(Color.WHITE)
                tv.background = rounded(theme.highlight, 16f)
            } else {
                tv.setTextColor(theme.textSecondary)
                tv.background = rounded(blend(theme.background, theme.highlight, 0.08f), 16f)
            }
        }
    }

    private fun fillContent() {
        val list = contentList ?: return
        list.removeAllViews()
        when (currentTab) {
            0 -> {
                list.addView(toggleRow("Long Line / Full Guideline", "Garis dari bola putih",
                    OverlaySettings.longGuideline) {
                    OverlaySettings.longGuideline = it; onRedraw()
                })
                list.addView(toggleRow("Ghost Ball / Prediction", "Cincin ghost ball & garis bola target",
                    OverlaySettings.ghostBall) {
                    OverlaySettings.ghostBall = it; onRedraw()
                })
                list.addView(lockedRow("Best Shot Solver", "Rekomendasi tembakan terbaik"))
                list.addView(lockedRow("Bank Shot Solver", "Hitung pantulan ke dinding meja"))
                list.addView(lockedRow("Scratch Warning", "Peringatan jika berpotensi foul"))
                list.addView(lockedRow("Combo & Carom Chain", "Urutan bola beruntun"))
                list.addView(lockedRow("Cue Ball Leave Marker", "Posisi bola putih setelah tembakan"))
            }
            1 -> {
                list.addView(sliderRow("Cue Power", "Kekuatan stik (simulasi)", 5, 100,
                    (OverlaySettings.cuePower * 100).toInt(), { "$it%" }, {
                        OverlaySettings.cuePower = it / 100f; onRedraw()
                    }))
                list.addView(sliderRow("Sudut Manual", "Dipakai jika stik tidak terlihat", 0, 360,
                    (OverlaySettings.manualAngleDeg + 180f).toInt(), { "${it - 180}°" }, {
                        OverlaySettings.manualAngleDeg = it - 180f; onRedraw()
                    }))
                list.addView(sliderRow("Aim Speed", "Kecepatan sudut mengikuti stik", 20, 100,
                    (OverlaySettings.aimSpeed * 100).toInt(), { "$it%" }, {
                        OverlaySettings.aimSpeed = it / 100f
                    }))
                list.addView(lockedRow("Swerve (Spin)", "Atur spin bola putih"))
                list.addView(lockedRow("Throw / Contact Deviation", "Pergeseran kontak"))
                list.addView(lockedRow("Prediction Depth", "Kedalaman perhitungan pantulan"))
            }
            else -> {
                list.addView(toggleRow("Info HUD", "Ringkasan status di samping bubble",
                    OverlaySettings.infoHud) {
                    OverlaySettings.infoHud = it; applyVisibility(); applyStatus()
                })
                list.addView(toggleRow("Sembunyikan Overlay", "Sembunyikan garis & penanda (deteksi tetap jalan)",
                    OverlaySettings.overlayHidden) {
                    OverlaySettings.overlayHidden = it; onRedraw()
                })
                list.addView(toggleRow("Tutup Otomatis", "Menu menutup sendiri saat tidak disentuh",
                    OverlaySettings.autoCollapse) {
                    OverlaySettings.autoCollapse = it
                })
                list.addView(toggleRow("Mode Diagnostik", "Jumlah bola, status stik & waktu deteksi di atas meja",
                    OverlaySettings.diagnostics) {
                    OverlaySettings.diagnostics = it; onRedraw()
                })
                list.addView(actionRow("Simpan Frame", "Frame mentah + anotasi deteksi ke Galeri (1 detik setelah ditekan)",
                    "SIMPAN") {
                    collapse()
                    onSaveFrame()
                })
                list.addView(sliderRow("Skala Overlay", "Ukuran bubble & menu", 80, 130,
                    (OverlaySettings.overlayScale * 100).toInt(), { "$it%" }, {
                        OverlaySettings.overlayScale = it / 100f
                    }, onStop = { rebuildForScale() }))
            }
        }
    }

    private fun rowContainer(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
        background = rounded(blend(theme.background, theme.highlight, 0.06f), 8f)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).also { it.bottomMargin = dp(4f) }
    }

    private fun titleBlock(title: String, subtitle: String, locked: Boolean): LinearLayout {
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(context).apply {
            text = title
            setTextColor(if (locked) disabledColor else theme.textPrimary)
            textSize = 12f * scale
        })
        col.addView(TextView(context).apply {
            text = subtitle
            setTextColor(if (locked) disabledColor else theme.textSecondary)
            textSize = 9f * scale
        })
        return col
    }

    private fun toggleRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ): View {
        val row = rowContainer()
        row.addView(titleBlock(title, subtitle, false),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(SwitchView(context, checked, onChange))
        return row
    }

    private fun actionRow(title: String, subtitle: String, label: String, onClick: () -> Unit): View {
        val row = rowContainer()
        row.addView(titleBlock(title, subtitle, false),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 10f * scale
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = rounded(blend(theme.background, theme.highlight, 0.55f), 8f, theme.highlight, 1f)
            setOnClickListener { onClick() }
        })
        return row
    }

    private fun lockedRow(title: String, subtitle: String): View {
        val row = rowContainer()
        row.addView(titleBlock(title, subtitle, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = "SEGERA"
            setTextColor(disabledColor)
            textSize = 8f * scale
            setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            background = rounded(Color.TRANSPARENT, 8f, disabledColor, 1f)
        })
        return row
    }

    private fun sliderRow(
        title: String,
        subtitle: String,
        minV: Int,
        maxV: Int,
        value: Int,
        format: (Int) -> String,
        onChange: (Int) -> Unit,
        onStop: (() -> Unit)? = null
    ): View {
        val row = rowContainer()
        row.orientation = LinearLayout.VERTICAL
        row.gravity = Gravity.START

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(titleBlock(title, subtitle, false),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val valueText = TextView(context).apply {
            text = format(value)
            setTextColor(theme.highlight)
            textSize = 12f * scale
            setTypeface(typeface, Typeface.BOLD)
        }
        top.addView(valueText)
        row.addView(top, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val bar = SeekBar(context).apply {
            this.max = maxV - minV
            progress = (value - minV).coerceIn(0, maxV - minV)
            progressTintList = ColorStateList.valueOf(theme.highlight)
            thumbTintList = ColorStateList.valueOf(theme.highlight)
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
        row.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return row
    }

    private fun expand() {
        expanded = true
        applyVisibility()
        scheduleCollapse()
        root.post { clampToScreen() }
    }

    private fun collapse() {
        expanded = false
        handler.removeCallbacks(collapseRunnable)
        applyVisibility()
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

    private fun attachDragAndTap(target: View, onTap: () -> Unit) {
        val slop = 10f * density
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var moved = false
        target.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downX = e.rawX
                    downY = e.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onTap()
                    true
                }
                else -> true
            }
        }
    }

    private fun attachDragOnly(target: View) {
        attachDragAndTap(target, onTap = {})
    }

    private inner class MenuRoot(ctx: Context) : FrameLayout(ctx) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            scheduleCollapse()
            return super.dispatchTouchEvent(ev)
        }
    }

    private inner class SwitchView(
        ctx: Context,
        private var checked: Boolean,
        private val onChange: (Boolean) -> Unit
    ) : View(ctx) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        init {
            setOnClickListener {
                checked = !checked
                invalidate()
                onChange(checked)
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(dp(38f), dp(20f))
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            trackPaint.color = if (checked) theme.highlight else offTrack
            canvas.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, trackPaint)
            val r = h / 2f - dp(2f)
            val cx = if (checked) w - h / 2f else h / 2f
            canvas.drawCircle(cx, h / 2f, r, knobPaint)
        }
    }

    private inner class CrownView(ctx: Context) : View(ctx) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.highlight
            style = Paint.Style.FILL
        }
        private val path = Path()

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            val side = min(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom)
                .toFloat()
            if (side <= 0f) return
            val ox = paddingLeft + (width - paddingLeft - paddingRight - side) / 2f
            val oy = paddingTop + (height - paddingTop - paddingBottom - side) / 2f
            fill.setShadowLayer(side * 0.12f, 0f, 0f, theme.highlight)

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
    }
}
