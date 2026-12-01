package com.poolpredictor2.vision

import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Batas area kain meja pada sebuah frame, dalam koordinat RELATIF (0..1) terhadap frame.
 * Dengan koordinat relatif, hasil tetap benar walaupun resolusi capture diubah.
 * frameWidth/frameHeight dicatat hanya untuk mengetahui orientasi frame saat deteksi.
 */
data class TableRegion(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val frameWidth: Int,
    val frameHeight: Int
) {
    val isLandscape: Boolean get() = frameWidth >= frameHeight
}

/**
 * Deteksi area kain biru meja 8 Ball Pool dari frame RGBA_8888.
 *
 * Langkah:
 * 1. Sampling grid kasar -> mask piksel "biru kain".
 * 2. Dilasi 3x3 supaya garis tipis (termasuk garis overlay sendiri) tidak memutus kain.
 * 3. Ambil komponen terhubung terbesar -> bounding box kasar.
 * 4. Validasi (rasio, ukuran, kepadatan).
 * 5. Haluskan tiap sisi dengan scanline piksel penuh + median.
 *
 * Hanya membaca buffer, tidak mengubah apa pun. Tanpa dependency tambahan.
 */
object TableDetector {

    private const val MIN_BLUE = 110
    private const val MIN_B_MINUS_R = 50
    private const val MIN_G_MINUS_R = 25

    // Warna kotak cyan overlay sendiri (ikut tertangkap capture, sekitar RGB 0,229,255) lolos tes kain di atas.
    // Kalau kotak itu menyentuh UI biru (kotak avatar, tombol kanan-atas), overlay menyambung UI itu ke
    // kain meja dan ROI melebar keluar meja. Piksel yang sangat cyan (R rendah, G tinggi, B hampir sama
    // dengan G) bukan kain: kain asli selalu punya B jauh di atas G.
    private const val CYAN_OVERLAY_MAX_R = 70
    private const val CYAN_OVERLAY_MIN_G = 170
    private const val CYAN_OVERLAY_MAX_B_MINUS_G = 35

    private const val MIN_ASPECT = 1.4f
    private const val MAX_ASPECT = 2.6f
    private const val MIN_WIDTH_FRACTION = 0.40f
    private const val MIN_HEIGHT_FRACTION = 0.30f
    private const val MIN_FILL = 0.50f

    private const val SCAN_LINES = 40
    private const val MIN_EDGE_SAMPLES = 5
    private const val RUN_LENGTH = 4

    // ---- Stabilisasi batas meja ----
    private const val STAB_TOL = 0.02f          // 2% dimensi frame (lebar utk kiri/kanan, tinggi utk atas/bawah)
    private const val EXPAND_CONFIRM = 2        // deteksi berturut-turut agar pelebaran >STAB_TOL diterima
    private const val SMOOTH_ALPHA = 0.5f       // penghalusan untuk pelebaran kecil (<= STAB_TOL)
    private const val LOCK_RESET_MS = 5000L     // tanpa deteksi valid selama ini -> kunci dilepas

    // ---- Log diagnostik (matikan dengan LOG_EDGE_RGB = false) ----
    private const val LOG_TAG = "PP2_TABLE"
    private const val LOG_EDGE_RGB = true
    private const val LOG_MIN_GAP_MS = 3000L
    private val SIDE = arrayOf("kiri", "atas", "kanan", "bawah")

    // State kunci: hanya diakses dari detect() yang @Synchronized.
    private val lockEdge = FloatArray(4)        // kiri, atas, kanan, bawah (relatif 0..1)
    private val pendExpand = IntArray(4)
    private var hasLock = false
    private var lockFrameW = 0
    private var lockFrameH = 0
    private var lastValidMs = 0L
    private var lastLogMs = 0L

    /**
     * Deteksi + stabilisasi. Signature tidak berubah, jadi pemanggil (PredictorService)
     * tidak perlu diubah.
     */
    @Synchronized
    fun detect(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): TableRegion? {
        val raw = detectRaw(buf, width, height, rowStride, pixelStride)
        return stabilize(raw, buf, width, height, rowStride, pixelStride)
    }

    /** Deteksi mentah satu frame (logika asli, tidak diubah). */
    private fun detectRaw(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): TableRegion? {
        if (width < 16 || height < 16) return null

        fun isCloth(x: Int, y: Int): Boolean {
            val idx = y * rowStride + x * pixelStride
            if (idx < 0 || idx + 2 >= buf.limit()) return false
            val r = buf.get(idx).toInt() and 0xFF
            val g = buf.get(idx + 1).toInt() and 0xFF
            val b = buf.get(idx + 2).toInt() and 0xFF
            val isOverlayCyan = r < CYAN_OVERLAY_MAX_R &&
                g > CYAN_OVERLAY_MIN_G &&
                (b - g) < CYAN_OVERLAY_MAX_B_MINUS_G
            return b >= MIN_BLUE &&
                (b - r) >= MIN_B_MINUS_R &&
                (g - r) >= MIN_G_MINUS_R &&
                b >= g &&
                !isOverlayCyan
        }

        fun runH(x: Int, y: Int, dir: Int): Boolean {
            for (k in 0 until RUN_LENGTH) {
                if (!isCloth(x + dir * k, y)) return false
            }
            return true
        }

        fun runV(x: Int, y: Int, dir: Int): Boolean {
            for (k in 0 until RUN_LENGTH) {
                if (!isCloth(x, y + dir * k)) return false
            }
            return true
        }

        // ---- 1. Mask grid kasar ----
        val step = max(2, width / 300)
        val gw = width / step
        val gh = height / step
        val mask = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                mask[gy * gw + gx] = isCloth(gx * step, gy * step)
            }
        }

        // ---- 2. Dilasi 3x3 ----
        val dil = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                if (!mask[gy * gw + gx]) continue
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val ny = gy + dy
                        val nx = gx + dx
                        if (ny in 0 until gh && nx in 0 until gw) dil[ny * gw + nx] = true
                    }
                }
            }
        }

        // ---- 3. Komponen terhubung terbesar (8 arah, berdasarkan mask yang sudah didilasi) ----
        val visited = BooleanArray(gw * gh)
        val stack = IntArray(gw * gh)
        var bestCount = 0
        var bestMinX = 0
        var bestMaxX = 0
        var bestMinY = 0
        var bestMaxY = 0

        for (start in 0 until gw * gh) {
            if (!dil[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var count = 0
            var minX = gw
            var maxX = -1
            var minY = gh
            var maxY = -1
            while (sp > 0) {
                val cell = stack[--sp]
                val cy = cell / gw
                val cx = cell % gw
                if (mask[cell]) {
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy
                }
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val ny = cy + dy
                        val nx = cx + dx
                        if (ny < 0 || ny >= gh || nx < 0 || nx >= gw) continue
                        val n = ny * gw + nx
                        if (dil[n] && !visited[n]) {
                            visited[n] = true
                            stack[sp++] = n
                        }
                    }
                }
            }
            if (count > bestCount) {
                bestCount = count
                bestMinX = minX
                bestMaxX = maxX
                bestMinY = minY
                bestMaxY = maxY
            }
        }
        if (bestCount == 0) return null

        // ---- 4. Validasi ----
        val cellsW = bestMaxX - bestMinX + 1
        val cellsH = bestMaxY - bestMinY + 1
        val coarseW = cellsW * step
        val coarseH = cellsH * step
        val aspect = coarseW.toFloat() / coarseH.toFloat()
        val fill = bestCount.toFloat() / (cellsW * cellsH).toFloat()
        if (aspect < MIN_ASPECT || aspect > MAX_ASPECT) return null
        if (coarseW < MIN_WIDTH_FRACTION * width) return null
        if (coarseH < MIN_HEIGHT_FRACTION * height) return null
        if (fill < MIN_FILL) return null

        val coarseL = bestMinX * step
        val coarseR = (bestMaxX + 1) * step
        val coarseT = bestMinY * step
        val coarseB = (bestMaxY + 1) * step

        // ---- 5. Haluskan tiap sisi (scanline piksel penuh, median) ----
        val win = 2 * step
        val lefts = ArrayList<Int>()
        val rights = ArrayList<Int>()
        val tops = ArrayList<Int>()
        val bottoms = ArrayList<Int>()

        for (i in 0 until SCAN_LINES) {
            val t = 0.2f + 0.6f * i / (SCAN_LINES - 1)

            val y = (coarseT + (coarseB - coarseT) * t).toInt().coerceIn(0, height - 1)
            // sisi kiri: dari luar ke dalam
            var x = max(0, coarseL - win)
            val xEnd = min(width - RUN_LENGTH, coarseL + win)
            while (x < xEnd) {
                if (runH(x, y, 1)) { lefts.add(x); break }
                x++
            }
            // sisi kanan: dari luar ke dalam
            x = min(width - 1, coarseR + win)
            val xMin = max(RUN_LENGTH, coarseR - win)
            while (x > xMin) {
                if (runH(x, y, -1)) { rights.add(x + 1); break }
                x--
            }

            val xx = (coarseL + (coarseR - coarseL) * t).toInt().coerceIn(0, width - 1)
            // sisi atas
            var yy = max(0, coarseT - win)
            val yEnd = min(height - RUN_LENGTH, coarseT + win)
            while (yy < yEnd) {
                if (runV(xx, yy, 1)) { tops.add(yy); break }
                yy++
            }
            // sisi bawah
            yy = min(height - 1, coarseB + win)
            val yMin = max(RUN_LENGTH, coarseB - win)
            while (yy > yMin) {
                if (runV(xx, yy, -1)) { bottoms.add(yy + 1); break }
                yy--
            }
        }

        val l = median(lefts) ?: coarseL
        val r = median(rights) ?: coarseR
        val t = median(tops) ?: coarseT
        val b = median(bottoms) ?: coarseB
        if (r <= l || b <= t) return null

        return TableRegion(
            left = l.toFloat() / width,
            top = t.toFloat() / height,
            right = r.toFloat() / width,
            bottom = b.toFloat() / height,
            frameWidth = width,
            frameHeight = height
        )
    }

    /**
     * Kunci batas meja per sisi.
     *
     * Untuk tiap sisi, "outward" = seberapa jauh hasil mentah lebih ke LUAR dari kunci
     * (positif = melebar, negatif = menyempit), dalam fraksi frame.
     * - outward <= 0           : tahan kunci (tidak ikut menyempit).
     * - 0 < outward <= 2%      : haluskan ke arah hasil mentah.
     * - outward > 2%           : tolak dulu; diterima setelah EXPAND_CONFIRM deteksi berturut-turut.
     * Kunci dilepas bila ukuran frame berubah atau meja tidak terdeteksi > LOCK_RESET_MS.
     */
    private fun stabilize(
        raw: TableRegion?,
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): TableRegion? {
        val now = System.nanoTime() / 1_000_000L
        if (hasLock && (width != lockFrameW || height != lockFrameH || now - lastValidMs > LOCK_RESET_MS)) {
            hasLock = false
            logLine("kunci dilepas (ukuran frame berubah atau meja hilang > ${LOCK_RESET_MS} ms)")
        }
        if (raw == null) return null
        lastValidMs = now

        val rawEdge = floatArrayOf(raw.left, raw.top, raw.right, raw.bottom)
        if (!hasLock) {
            for (i in 0..3) {
                lockEdge[i] = rawEdge[i]
                pendExpand[i] = 0
            }
            hasLock = true
            lockFrameW = width
            lockFrameH = height
            logLine("kunci awal L/T/R/B px = ${edgePx(rawEdge, width, height)}")
            return raw
        }

        val prevLock = lockEdge.copyOf()
        val note = StringBuilder()
        var deviated = false
        for (i in 0..3) {
            val outward = if (i < 2) lockEdge[i] - rawEdge[i] else rawEdge[i] - lockEdge[i]
            if (abs(outward) > STAB_TOL) deviated = true
            when {
                outward <= 0f -> {
                    pendExpand[i] = 0
                    if (outward < -STAB_TOL) note.append(" [${SIDE[i]}: menyempit ditahan]")
                }
                outward <= STAB_TOL -> {
                    lockEdge[i] += SMOOTH_ALPHA * (rawEdge[i] - lockEdge[i])
                    pendExpand[i] = 0
                }
                else -> {
                    pendExpand[i]++
                    if (pendExpand[i] >= EXPAND_CONFIRM) {
                        lockEdge[i] = rawEdge[i]
                        pendExpand[i] = 0
                        note.append(" [${SIDE[i]}: melebar diterima]")
                    } else {
                        note.append(" [${SIDE[i]}: melebar menunggu ${pendExpand[i]}/$EXPAND_CONFIRM]")
                    }
                }
            }
        }

        // Pengaman: kalau kunci jadi tidak masuk akal, pakai hasil mentah dan mulai ulang.
        if (lockEdge[2] <= lockEdge[0] || lockEdge[3] <= lockEdge[1]) {
            for (i in 0..3) {
                lockEdge[i] = rawEdge[i]
                pendExpand[i] = 0
            }
            return raw
        }

        if (LOG_EDGE_RGB && deviated && now - lastLogMs >= LOG_MIN_GAP_MS) {
            lastLogMs = now
            logLine(
                "tepi beda L/T/R/B px: mentah=${edgePx(rawEdge, width, height)} " +
                    "kunci_lama=${edgePx(prevLock, width, height)} " +
                    "kunci_baru=${edgePx(lockEdge, width, height)}$note"
            )
            for (i in 0..3) {
                val outward = if (i < 2) prevLock[i] - rawEdge[i] else rawEdge[i] - prevLock[i]
                if (abs(outward) > STAB_TOL) {
                    logSideRgb(buf, width, height, rowStride, pixelStride, i, rawEdge, prevLock)
                }
            }
        }

        return raw.copy(
            left = lockEdge[0],
            top = lockEdge[1],
            right = lockEdge[2],
            bottom = lockEdge[3]
        )
    }

    private fun edgePx(e: FloatArray, width: Int, height: Int): String =
        "${(e[0] * width).toInt()}/${(e[1] * height).toInt()}/${(e[2] * width).toInt()}/${(e[3] * height).toInt()}"

    /**
     * Log RGB piksel di sekitar sisi yang berbeda (antara posisi mentah dan posisi kunci),
     * di 3 baris/kolom. Format: posisi:(r,g,b)+ kalau lolos ambang kain, atau -BRGg kalau gagal
     * (B: b < MIN_BLUE, R: b-r < MIN_B_MINUS_R, G: g-r < MIN_G_MINUS_R, g: b < g).
     * Koordinat dalam piksel frame capture.
     */
    private fun logSideRgb(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        side: Int,
        rawEdge: FloatArray,
        prevLock: FloatArray
    ) {
        val scanAlongX = side == 0 || side == 2
        val dim = if (scanAlongX) width else height
        val rawPx = (rawEdge[side] * dim).toInt()
        val lockPx = (prevLock[side] * dim).toInt()
        val lo = max(0, min(rawPx, lockPx) - 4)
        val hi = min(dim - 1, max(rawPx, lockPx) + 4)
        val step = max(3, (hi - lo) / 12)

        for (frac in floatArrayOf(0.3f, 0.5f, 0.7f)) {
            val fixed = if (scanAlongX) {
                ((prevLock[1] + (prevLock[3] - prevLock[1]) * frac) * height).toInt()
            } else {
                ((prevLock[0] + (prevLock[2] - prevLock[0]) * frac) * width).toInt()
            }
            val sb = StringBuilder()
            var p = lo
            while (p <= hi) {
                val x = if (scanAlongX) p else fixed
                val y = if (scanAlongX) fixed else p
                sb.append(' ').append(p).append(':').append(rgbText(buf, width, height, rowStride, pixelStride, x, y))
                p += step
            }
            logLine("RGB tepi ${SIDE[side]} (mentah=$rawPx kunci=$lockPx) @${if (scanAlongX) "y" else "x"}=$fixed:$sb")
        }
    }

    private fun rgbText(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        x: Int,
        y: Int
    ): String {
        if (x < 0 || y < 0 || x >= width || y >= height) return "(-)"
        val idx = y * rowStride + x * pixelStride
        if (idx < 0 || idx + 2 >= buf.limit()) return "(-)"
        val r = buf.get(idx).toInt() and 0xFF
        val g = buf.get(idx + 1).toInt() and 0xFF
        val b = buf.get(idx + 2).toInt() and 0xFF
        val flags = StringBuilder()
        if (b < MIN_BLUE) flags.append('B')
        if (b - r < MIN_B_MINUS_R) flags.append('R')
        if (g - r < MIN_G_MINUS_R) flags.append('G')
        if (b < g) flags.append('g')
        return "($r,$g,$b)" + if (flags.isEmpty()) "+" else "-$flags"
    }

    private fun logLine(msg: String) {
        if (!LOG_EDGE_RGB) return
        try {
            Log.d(LOG_TAG, msg)
        } catch (_: RuntimeException) {
            // lingkungan tanpa android.util.Log (mis. unit test JVM): abaikan
        }
    }

    private fun median(values: MutableList<Int>): Int? {
        if (values.size < MIN_EDGE_SAMPLES) return null
        values.sort()
        return values[values.size / 2]
    }
}
