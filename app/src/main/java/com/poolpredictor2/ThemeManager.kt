package com.poolpredictor2

import android.content.Context
import android.graphics.Color
import android.util.Log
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
        val danger: Int = Color.parseColor("#FF1E2D"),
        val glow: Int = Color.parseColor("#FF1E2D"),
        val description: String = "",
        val blinkDurationMs: Long = 950L,
        val pulseDurationMs: Long = 1800L
    )

    data class ThemeInfo(
        val key: String,
        val name: String,
        val description: String,
        val accent: Int,
        val highlight: Int
    )

    private var currentKey: String = "blood_moon"
    private var cachedRoot: JSONObject? = null

    var currentTheme: OverlayTheme = defaultBloodMoon()
        private set

    init {
        currentTheme = loadActiveTheme()
    }

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    fun loadActiveTheme(): OverlayTheme {
        return try {
            val root = loadRoot()
            val themesObj = root?.optJSONObject("themes")
            if (root == null || themesObj == null) {
                return defaultBloodMoon().also { currentTheme = it }
            }

            // Schema version check (non-fatal, hanya warning)
            val schemaVersion = root.optInt("schema_version", 1)
            if (schemaVersion > SUPPORTED_SCHEMA_VERSION) {
                Log.w(TAG, "Unknown schema_version=$schemaVersion, using best-effort parse")
            }

            val fallbackKey = root.optString("fallback_theme", FALLBACK_KEY)
            val jsonActiveKey = root.optString("active_theme", fallbackKey)
            val savedKey = loadSavedKey()

            val resolvedKey = when {
                savedKey != null && themesObj.has(savedKey) -> savedKey
                themesObj.has(jsonActiveKey) -> jsonActiveKey
                themesObj.has(fallbackKey) -> fallbackKey
                themesObj.length() > 0 -> themesObj.keys().asSequence().firstOrNull()
                    ?: FALLBACK_KEY
                else -> FALLBACK_KEY
            }

            val obj = themesObj.optJSONObject(resolvedKey)
            if (obj == null) {
                return defaultBloodMoon().also { currentTheme = it }
            }

            val resolved = parseThemeObject(resolvedKey, obj)
            currentKey = resolvedKey
            currentTheme = resolved
            resolved
        } catch (e: Throwable) {
            Log.e(TAG, "loadActiveTheme failed", e)
            defaultBloodMoon().also { currentTheme = it }
        }
    }

    fun switchTheme(themeKey: String): Boolean {
        return try {
            val root = loadRoot() ?: return false
            val themesObj = root.optJSONObject("themes") ?: return false
            val obj = themesObj.optJSONObject(themeKey) ?: return false

            // Validasi field kritis (non-fatal, fallback per-field tetap jalan)
            val missing = REQUIRED_FIELDS.filter { !obj.has(it) }
            if (missing.isNotEmpty()) {
                Log.w(TAG, "Theme '$themeKey' missing fields: $missing — using fallbacks")
            }

            val resolved = parseThemeObject(themeKey, obj)
            currentKey = themeKey
            currentTheme = resolved
            saveActiveKey(themeKey)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "switchTheme('$themeKey') failed", e)
            false
        }
    }

    /**
     * Direct-override theme (tidak dari JSON).
     * currentKey disesuaikan best-effort dengan mencari match nama di JSON,
     * kalau tidak ketemu currentKey dikosongkan supaya tidak menipu getCurrentKey().
     */
    fun switchTheme(theme: OverlayTheme): Boolean {
        currentTheme = theme
        currentKey = try {
            findKeyByName(theme.name) ?: ""
        } catch (_: Throwable) {
            ""
        }
        return true
    }

    /**
     * Cycle ke theme berikutnya (urut sesuai urutan key di JSON).
     * Berlaku untuk semua theme, bukan cuma 2.
     */
    fun switchTheme(): Boolean {
        val keys = getThemeKeys()
        if (keys.isEmpty()) return false
        val idx = keys.indexOf(currentKey)
        val next = keys[(idx + 1) % keys.size]
        return switchTheme(next)
    }

    fun getCurrentKey(): String = currentKey

    /** Daftar key theme sesuai urutan di JSON. */
    fun getThemeKeys(): List<String> {
        return try {
            val root = loadRoot() ?: return emptyList()
            val themesObj = root.optJSONObject("themes") ?: return emptyList()
            themesObj.keys().asSequence().toList()
        } catch (e: Throwable) {
            Log.e(TAG, "getThemeKeys failed", e)
            emptyList()
        }
    }

    /** Metadata ringan untuk theme picker (grid preview). */
    fun listThemes(): List<ThemeInfo> {
        return try {
            val root = loadRoot() ?: return emptyList()
            val themesObj = root.optJSONObject("themes") ?: return emptyList()
            themesObj.keys().asSequence().mapNotNull { key ->
                val obj = themesObj.optJSONObject(key) ?: return@mapNotNull null
                ThemeInfo(
                    key = key,
                    name = obj.optString("name", key),
                    description = obj.optString("description", ""),
                    accent = parseColorOr(obj, "accent", "#8A0314"),
                    highlight = parseColorOr(obj, "highlight", "#FF1E2D")
                )
            }.toList()
        } catch (e: Throwable) {
            Log.e(TAG, "listThemes failed", e)
            emptyList()
        }
    }

    /** Paksa reload dari assets (misal setelah update JSON saat runtime). */
    fun invalidateCache() {
        cachedRoot = null
    }

    // ---------------------------------------------------------------------
    // Internal
    // ---------------------------------------------------------------------

    private fun loadRoot(): JSONObject? {
        cachedRoot?.let { return it }
        return try {
            val raw = context.assets.open("themes.json").bufferedReader().use { it.readText() }
            JSONObject(raw).also { cachedRoot = it }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to load themes.json", e)
            null
        }
    }

    private fun parseThemeObject(key: String, obj: JSONObject): OverlayTheme {
        return OverlayTheme(
            name = obj.optString("name", key),
            background = parseColorOr(obj, "background", "#0A0000"),
            panel = parseColorOr(obj, "panel", "#160406"),
            panelSecondary = parseColorOr(obj, "panelSecondary", "#22060A"),
            accent = parseColorOr(obj, "accent", "#8A0314"),
            highlight = parseColorOr(obj, "highlight", "#FF1E2D"),
            border = parseColorOr(obj, "border", "#5C0914"),
            textPrimary = parseColorOr(obj, "text_primary", "#F7ECEE"),
            textSecondary = parseColorOr(obj, "text_secondary", "#B3999E"),
            textDisabled = parseColorOr(obj, "text_disabled", "#6E585D"),
            trackOff = parseColorOr(obj, "track_off", "#070203"),
            success = parseColorOr(obj, "success", "#2EE66B"),
            warning = parseColorOr(obj, "warning", "#FFB300"),
            danger = parseColorOr(obj, "danger", "#FF1E2D"),
            glow = parseColorOr(obj, "glow", "#FF1E2D"),
            description = obj.optString("description", ""),
            blinkDurationMs = obj.optLong("blink_duration_ms", 950L)
                .coerceIn(100L, 5000L),
            pulseDurationMs = obj.optLong("pulse_duration_ms", 1800L)
                .coerceIn(200L, 10000L)
        )
    }

    private fun parseColorOr(obj: JSONObject, key: String, fallbackHex: String): Int {
        val hex = obj.optString(key, fallbackHex)
        return try {
            Color.parseColor(hex)
        } catch (_: IllegalArgumentException) {
            try {
                Color.parseColor(fallbackHex)
            } catch (_: IllegalArgumentException) {
                Color.WHITE
            }
        }
    }

    private fun findKeyByName(name: String): String? {
        val root = loadRoot() ?: return null
        val themesObj = root.optJSONObject("themes") ?: return null
        themesObj.keys().asSequence().forEach { key ->
            val obj = themesObj.optJSONObject(key)
            if (obj != null && obj.optString("name", "").equals(name, ignoreCase = true)) {
                return key
            }
        }
        return null
    }

    private fun loadSavedKey(): String? = try {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_THEME, null)
    } catch (_: Throwable) {
        null
    }

    private fun saveActiveKey(themeKey: String) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE_THEME, themeKey)
                .apply()
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to save active theme", e)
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
        textDisabled = Color.parseColor("#6E585D"),
        trackOff = Color.parseColor("#070203"),
        success = Color.parseColor("#2EE66B"),
        warning = Color.parseColor("#FFB300"),
        danger = Color.parseColor("#FF1E2D"),
        glow = Color.parseColor("#FF1E2D"),
        description = "Horror crimson — darah kental dan bara",
        blinkDurationMs = 950L,
        pulseDurationMs = 1800L
    )

    companion object {
        private const val TAG = "ThemeManager"
        private const val PREFS_NAME = "poolpredictor_theme"
        private const val KEY_ACTIVE_THEME = "active_theme"
        private const val FALLBACK_KEY = "blood_moon"
        private const val SUPPORTED_SCHEMA_VERSION = 2
        private val REQUIRED_FIELDS = listOf(
            "background", "panel", "text_primary", "accent", "highlight"
        )
    }
}
