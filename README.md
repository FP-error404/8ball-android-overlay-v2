# 🌑 FP-error404 - Blood Moon Edition (PoolPredictor2)

> **"Next-Gen Computer Vision & AI-Powered 8 Ball Pool Assistant."**

[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.22-blue.svg?style=for-the-badge&logo=kotlin)](https://kotlinlang.org)
[![Android](https://img.shields.io/badge/Android-8.0%2B-green.svg?style=for-the-badge&logo=android)](https://developer.android.com)
[![Computer Vision](https://img.shields.io/badge/Computer_Vision-Hough_Transform-purple.svg?style=for-the-badge)](https://en.wikipedia.org/wiki/Hough_transform)
[![AI Assisted](https://img.shields.io/badge/AI_Assisted-Claude_%7C_ChatGPT-red.svg?style=for-the-badge)](https://github.com)

**FP-error404** adalah sebuah *Android Overlay* canggih yang dirancang untuk menganalisis meja 8 Ball Pool secara *real-time* menggunakan **Computer Vision** murni (tanpa *Memory Injection/Root*). Project ini menggabungkan deteksi bola presisi tinggi, kalkulasi geometri fisika, dan eksekusi *gesture* otomatis melalui *Accessibility Service*.

---

## ✨ Fitur Utama

*   🎯 **Advanced Hough Transform Detector**: Mampu mendeteksi hingga 15+ bola secara bersamaan, bahkan dalam kondisi bola berhimpitan (rack awal), tanpa bergantung pada deteksi warna kontur yang rapuh.
*   🧠 **Adaptive Auto-Aim**: Menggunakan sistem *Closed-Loop Learning* untuk mempelajari sensitivitas layar dan menggerakkan stik secara tangensial (melengkung) layaknya manusia.
*   🤖 **Auto-Play Execution**: Mengeksekusi tembakan secara otomatis dengan menarik *Power Slider* (bukan swipe meja) menggunakan *State Machine* yang aman.
*   📸 **Decision Snapshot Sync**: Sinkronisasi data antar *frame* untuk mencegah bot menembak menggunakan data posisi bola yang sudah basi (*stale data*).
*   🛡️ **Anti-Self-Occlusion**: Garis *overlay* dirancang agar tidak menutupi garis putih panduan bawaan game, memastikan `AimRefiner` selalu membaca sudut dengan akurat.
*   🎈 **Floating Bubble UI**: Kontrol penuh (Play/Pause/Stop) dalam bentuk gelembung melayang yang bisa digeser (draggable).

---

## 🏗️ Arsitektur Project

Project ini dibangun dengan prinsip *Separation of Concerns*:

| Modul | Deskripsi |
| :--- | :--- |
| `PredictorService.kt` | *Main orchestrator* (Lifecycle, Frame Capture, Decision Engine). |
| `vision/TargetBallDetector.kt` | Core CV, menggunakan Sobel + Gradient Hough Voting (Native Kotlin). |
| `vision/AimRefiner.kt` | Pembaca garis putih panduan game & penghalus sudut stik. |
| `geometry/ShotGeometry.kt` | Kalkulator fisika pantulan, tabrakan, dan *Pocket Snapping*. |
| `AimController.kt` | Sistem kendali swipe adaptif (Coarse & Fine zones). |
| `GestureExecutor.kt` | Eksekutor sentuhan (Accessibility) dengan *State Machine* anti-freeze. |
| `ui/AutoPlayBubbleView.kt`| UI gelembung kendali melayang. |

---

## 🚀 Cara Build (GitHub Actions)

Project ini didesain untuk bisa di-*build* langsung dari HP menggunakan **GitHub Actions**, tanpa perlu Android Studio.

1. Fork atau *Clone* repository ini.
2. Lakukan perubahan kode (jika ada).
3. *Push* ke branch `main`.
4. Buka tab **Actions** di GitHub, tunggu hingga workflow `Build APK` selesai (centang hijau).
5. Download *Artifact* `app-debug.apk` di bagian bawah halaman workflow.
6. *Install* di HP Android lu.

---

## ⚠️ Disclaimer

> **PENTING:** Project ini dibuat murni untuk **tujuan edukasi** (belajar Computer Vision, Android Accessibility, dan Software Architecture). 
> 
> *   Penggunaan *tools* ini di dalam game (terutama mode *online*) sangat berisiko terkena **Banned Permanen** dari Miniclip. 
> *   Penulis tidak bertanggung jawab atas kerugian (akun hilang, koin di-reset) yang disebabkan oleh penggunaan *tools* ini.
> *   Gunakan di meja latihan (*Offline/Practice*) atau akun *burner* untuk eksperimen.

---

## 🤝 Credits

Dibangun dengan perpaduan **darah, keringat, dan begadang** oleh **FP-error404**.
Kolaborasi *Pair-Programming* bersama:
*   🧠 **Claude 3.5 Sonnet** (Lead Developer & Bug Hunter)
*   🤖 **ChatGPT (GPT-4o)** (Senior Code Reviewer & Architect)
*   🐋 **DeepSeek** (Partner Ngobrol & Debugging Santai)

---
*“The best way to predict the future is to code it.”* 💀
