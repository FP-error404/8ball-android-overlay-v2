package com.poolpredictor2

import android.content.Context
import android.graphics.Color
import org.json.JSONObject

class ThemeManager(private val context: Context) {

    data class OverlayTheme(
        val name: String,
        val background: Int,
        val panel: Int,
        val panelSecondary: Int,
        val accent: Int,
        val highlight: Int,
        val border: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textDisabled: Int,
        val trackOff: Int = Color.parseColor("#070203"),
        val success: Int = Color.parseColor("#2EE66B"),
        val warning: Int = Color.parseColor("#FFB300"),
        val danger: Int = Color.parseColor("#FF1E2D")
    )

    // Key tema yang aktif sekarang, biar bisa di-switch dari Launcher / Service
    private var currentKey: String = "blood_moon"

    // Ini yang dicari PredictorService.kt:1325 -> themeManager.currentTheme
    var currentTheme: OverlayTheme = defaultBloodMoon()
        private set

    init {
        // Pas pertama dibuat, langsung load yang active_theme di themes.json
        currentTheme = loadActiveTheme()
    }

    fun loadActiveTheme(): OverlayTheme {
        return try {
            val raw = context.assets.open("themes.json").bufferedReader().use { it.readText() }
            val root = JSONObject(raw)
            val activeKey = root.optString("active_theme", "blood_moon")
            currentKey = activeKey
            val themesObj = root.optJSONObject("themes")
            val obj = themesObj?.optJSONObject(activeKey) ?: themesObj?.optJSONObject("blood_moon")
            if (obj != null) {
                val t = OverlayTheme(
                    name = obj.optString("name", "Blood Moon"),
                    background = parseColorOr(obj, "background", "#0A0000"),
                    panel = parseColorOr(obj, "panel", "#160406"),
                    panelSecondary = parseColorOr(obj, "panelSecondary", "#22060A"),
                    accent = parseColorOr(obj, "accent", "#8A0314"),
                    highlight = parseColorOr(obj, "highlight", "#FF1E2D"),
                    border = parseColorOr(obj, "border", "#5C0914"),
                    textPrimary = parseColorOr(obj, "text_primary", "#F7ECEE"),
                    textSecondary = parseColorOr(obj, "text_secondary", "#B3999E"),
                    textDisabled = parseColorOr(obj, "text_disabled", "#6E585D")
                )
                currentTheme = t
                t
            } else {
                val t = defaultBloodMoon()
                currentTheme = t
                t
            }
        } catch (_: Throwable) {
            val t = defaultBloodMoon()
            currentTheme = t
            t
        }
    }

    // Ini yang dicari LauncherActivity + PredictorService -> switchTheme(...)
    // Support 3 cara panggil biar gak error lagi:
    // switchTheme("obsidian_stealth"), switchTheme(themeObj), switchTheme() buat toggle
    fun switchTheme(themeKey: String): OverlayTheme {
        return try {
            val raw = context.assets.open("themes.json").bufferedReader().use { it.readText() }
            val root = JSONObject(raw)
            val themesObj = root.optJSONObject("themes")
            val obj = themesObj?.optJSONObject(themeKey) ?: themesObj?.optJSONObject("blood_moon")
            if (obj != null) {
                val t = OverlayTheme(
                    name = obj.optString("name", "Blood Moon"),
                    background = parseColorOr(obj, "background", "#0A0000"),
                    panel = parseColorOr(obj, "panel", "#160406"),
                    panelSecondary = parseColorOr(obj, "panelSecondary", "#22060A"),
                    accent = parseColorOr(obj, "accent", "#8A0314"),
                    highlight = parseColorOr(obj, "highlight", "#FF1E2D"),
                    border = parseColorOr(obj, "border", "#5C0914"),
                    textPrimary = parseColorOr(obj, "text_primary", "#F7ECEE"),
                    textSecondary = parseColorOr(obj, "text_secondary", "#B3999E"),
                    textDisabled = parseColorOr(obj, "text_disabled", "#6E585D")
                )
                currentKey = themeKey
                currentTheme = t
                // Simpan pilihan biar gak balik ke blood_moon pas app di-restart
                try {
                    context.getSharedPreferences("poolpredictor_theme", Context.MODE_PRIVATE)
                        .edit().putString("active_theme", themeKey).apply()
                } catch (_: Throwable) {}
                t
            } else {
                currentTheme
            }
        } catch (_: Throwable) {
            currentTheme
        }
    }

    fun switchTheme(theme: OverlayTheme): OverlayTheme {
        currentTheme = theme
        return theme
    }

    fun switchTheme(): OverlayTheme {
        // Kalo dipanggil tanpa argumen, toggle blood_moon <-> obsidian_stealth
        val next = if (currentKey == "blood_moon") "obsidian_stealth" else "blood_moon"
        return switchTheme(next)
    }

    fun getCurrentKey(): String = currentKey

    private fun parseColorOr(obj: JSONObject, key: String, fallbackHex: String): Int {
        val hex = obj.optString(key, fallbackHex)
        return try {
            Color.parseColor(hex)
        } catch (_: IllegalArgumentException) {
            Color.parseColor(fallbackHex)
        }
    }

    private fun defaultBloodMoon() = OverlayTheme(
        name = "Blood Moon",
        background = Color.parseColor("#0A0000"),
        panel = Color.parseColor("#160406"),
        panelSecondary = Color.parseColor("#22060A"),
        accent = Color.parseColor("#8A0314"),
        highlight = Color.parseColor("#FF1E2D"),
        border = Color.parseColor("#5C0914"),
        textPrimary = Color.parseColor("#F7ECEE"),
        textSecondary = Color.parseColor("#B3999E"),
        textDisabled = Color.parseColor("#6E585D")
    )
}
