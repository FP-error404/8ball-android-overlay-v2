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

    fun loadActiveTheme(): OverlayTheme {
        return try {
            val raw = context.assets.open("themes.json").bufferedReader().use { it.readText() }
            val root = JSONObject(raw)
            val activeKey = root.optString("active_theme", "blood_moon")
            val themesObj = root.optJSONObject("themes")
            val obj = themesObj?.optJSONObject(activeKey) ?: themesObj?.optJSONObject("blood_moon")
            if (obj != null) {
                OverlayTheme(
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
            } else {
                defaultBloodMoon()
            }
        } catch (_: Throwable) {
            defaultBloodMoon()
        }
    }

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
