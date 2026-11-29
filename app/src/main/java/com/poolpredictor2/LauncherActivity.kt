package com.poolpredictor2

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.poolpredictor2.ui.OverlaySettings

class LauncherActivity : AppCompatActivity() {

    private lateinit var themeManager: ThemeManager

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(this, PredictorService::class.java).apply {
                putExtra(PredictorService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(PredictorService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            Toast.makeText(this, "Overlay + capture jalan", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Izin tangkap layar ditolak", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        themeManager = ThemeManager(this)
        val prefs = getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
        val savedThemeId = prefs.getString(Config.KEY_THEME_ID, Config.DEFAULT_THEME_ID)
            ?: Config.DEFAULT_THEME_ID
        themeManager.switchTheme(savedThemeId)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val title = TextView(this).apply {
            text = "PoolPredictor2 - 2 Garis"
            textSize = 20f
        }
        layout.addView(title)

        val themeLabel = TextView(this).apply {
            text = "Tema:"
        }
        layout.addView(themeLabel)

        val themeSpinner = Spinner(this)
        val themes = listOf(
            "blood_moon",
            "obsidian_stealth"
        )
        val themeAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            themes
        )
        themeSpinner.adapter = themeAdapter
        val initialThemeIdx = themes.indexOf(savedThemeId).coerceAtLeast(0)
        themeSpinner.setSelection(initialThemeIdx)

        themeSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    val selectedTheme = themes[position]
                    prefs.edit().putString(Config.KEY_THEME_ID, selectedTheme).apply()
                    themeManager.switchTheme(selectedTheme)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        layout.addView(themeSpinner)

        val initialPower = OverlaySettings.cuePower.coerceIn(0.05f, 1.0f)
        OverlaySettings.cuePower = initialPower
        val initialPct = (initialPower * 100f).toInt().coerceIn(0, 100)

        val powerLabel = TextView(this).apply {
            text = "Power: $initialPct%"
        }
        layout.addView(powerLabel)

        val powerSeek = SeekBar(this).apply {
            max = 100
            progress = initialPct
        }

        powerSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    val ratio = (progress.coerceIn(5, 100)) / 100f
                    OverlaySettings.cuePower = ratio
                    powerLabel.text = "Power: ${(ratio * 100f).toInt()}%"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            }
        )
        layout.addView(powerSeek)

        val startBtn = Button(this).apply {
            text = "Start Overlay (2 Garis)"
        }

        startBtn.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Aktifkan izin 'Tampilkan di atas aplikasi lain' dulu",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return@setOnClickListener
            }
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }
        layout.addView(startBtn)

        val stopBtn = Button(this).apply {
            text = "Stop Overlay"
        }

        stopBtn.setOnClickListener {
            stopService(
                Intent(
                    this@LauncherActivity,
                    PredictorService::class.java
                )
            )
            Toast.makeText(
                this@LauncherActivity,
                "Overlay stop",
                Toast.LENGTH_SHORT
            ).show()
        }
        layout.addView(stopBtn)

        val modeLabel = if (Config.USE_MOCK_DATA) "MOCK" else "LIVE"
        val info = TextView(this).apply {
            text = "LOCK: 2 garis\nWarna mengikuti bola target\nPower-aware\nNo Auto Play\nMode: $modeLabel"
            textSize = 12f
        }
        layout.addView(info)

        setContentView(layout)
    }
}
