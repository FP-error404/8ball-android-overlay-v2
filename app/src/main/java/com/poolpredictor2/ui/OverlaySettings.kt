package com.poolpredictor2.ui

/**
 * Pengaturan yang bisa diubah dari menu overlay. Dibaca oleh PredictorService
 * (thread utama dan thread capture), jadi semuanya @Volatile.
 */
object OverlaySettings {
    // Aiming
    @Volatile var longGuideline = true     // garis dari bola putih
    @Volatile var ghostBall = true         // garis bola target (dan penanda ujungnya)
    @Volatile var ghostCircle = false      // lingkaran transparan ghost ball (default mati: bikin ramai dan ikut tertangkap capture)

    // Power & Spin
    @Volatile var cuePower = 0.72f         // 0.05 .. 1.0
    @Volatile var manualAngleDeg = -18.5f  // dipakai saat stik tidak terlihat
    @Volatile var aimSpeed = 0.6f          // 0.2 .. 1.0, kecepatan sudut mengikuti stik

    // HUD & Overlay
    @Volatile var infoHud = true           // ringkasan status di samping bubble
    @Volatile var overlayHidden = false    // sembunyikan gambar overlay (deteksi tetap jalan)
    @Volatile var autoCollapse = true      // menu menutup sendiri saat tidak disentuh
    @Volatile var overlayScale = 1.0f      // 0.8 .. 1.3, skala bubble dan menu
    @Volatile var diagnostics = false      // baris diagnostik (jumlah bola, stik, waktu deteksi) di atas meja

    // Auto Play: posisi bar power di game (pecahan ukuran layar penuh) dan opsi
    @Volatile var powerBarX = 0.080f           // tengah bar power (kiri layar)
    @Volatile var powerBarStartY = 0.38f       // titik pegangan stik (atas bar)
        set(value) {
            if (value.isFinite() && value in 0f..1f && value < powerBarFullY) field = value
        }
    @Volatile var powerBarFullY = 0.82f        // titik tarik untuk power 100% (bawah bar)
        set(value) {
            if (value.isFinite() && value in 0f..1f && value > powerBarStartY) field = value
        }
    @Volatile var showPowerBarMarkers = false  // gambar penanda titik swipe supaya bisa disetel
    @Volatile var autoPlayPocketOnly = false   // true = hanya tembak kalau prediksi masuk poket

    /** Kontrak koordinat power bar; urutan vertikal harus selalu start lalu full. */
    fun isPowerBarConfigValid(): Boolean =
        powerBarStartY.isFinite() && powerBarFullY.isFinite() &&
            powerBarStartY in 0f..1f && powerBarFullY in 0f..1f &&
            powerBarFullY > powerBarStartY

    // Planner & aturan
    @Volatile var bestShot = true              // gambar rekomendasi tembakan terbaik (emas)
    @Volatile var autoAim = true               // Auto Play memutar bidikan ke rekomendasi sebelum menembak
    @Volatile var autoPower = true             // power dihitung bot (jarak + sudut potong), bukan slider Cue Power
    @Volatile var houghDetector = true         // true = detektor Hough radius tetap (baru); false = detektor kontur lama
    @Volatile var relaxBallDetection = true    // deteksi bola longgar di semua area (bukan hanya dekat sinar bidik)
    @Volatile var powerScale = 1.0f            // skala kekuatan power otomatis (0.5 - 1.5)
    @Volatile var playerGroup = 0              // 0 = bebas, 1 = solid (1-7), 2 = stripe (9-15)
}
