package com.poolpredictor2.ui

/**
 * Pengaturan yang bisa diubah dari menu overlay. Dibaca oleh PredictorService
 * (thread utama dan thread capture), jadi semuanya @Volatile.
 */
object OverlaySettings {
    // Aiming
    @Volatile var longGuideline = true     // garis dari bola putih
    @Volatile var ghostBall = true         // cincin ghost ball + garis bola target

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
}
