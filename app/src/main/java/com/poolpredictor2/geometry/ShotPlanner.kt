package com.poolpredictor2.geometry

import com.poolpredictor2.geometry.ShotGeometry.BallState
import com.poolpredictor2.geometry.ShotGeometry.TableBounds
import com.poolpredictor2.geometry.ShotGeometry.Vec2
import com.poolpredictor2.vision.TargetBallAppearance
import com.poolpredictor2.vision.TargetBallColor
import com.poolpredictor2.vision.TargetBallPattern
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Pemilih tembakan (Best Shot Solver) + validasi aturan 8 Ball Pool.
 *
 * Murni geometri di koordinat layar (px), tanpa Android: bisa diuji terpisah.
 * Semua angka heuristik (batas potong, skor, power) belum dikalibrasi ke game; ubah di konstanta
 * bagian atas setelah pengujian.
 */
object ShotPlanner {

    enum class Group { OPEN, SOLID, STRIPE }

    /** Satu rencana tembakan: bola target -> poket, beserta arah bidik bola putih. */
    data class Candidate(
        val targetNumber: Int,
        val pocketIndex: Int,
        val cue: Vec2,
        val target: Vec2,
        val pocket: Vec2,
        val ghost: Vec2,
        val ballRadius: Float,
        /** Arah gerak bola putih menuju ghost ball, derajat (atan2(dy, dx), sumbu y ke bawah). */
        val aimAngleDeg: Float,
        val cutDeg: Float,
        val cueToGhost: Float,
        val targetToPocket: Float,
        val scratchRisk: Boolean,
        /** Power dasar 0..1 dari model jarak (skala 100%); pakai [powerFor] untuk menerapkan skala kekuatan. */
        val suggestedPower: Float,
        val score: Float
    )

    // ---- Heuristik (ubah setelah tes) ----
    private const val MAX_CUT_DEG = 70f           // potongan lebih tipis dari ini dianggap tidak realistis
    private const val CORNER_APPROACH_DEG = 58f   // sudut masuk maksimum ke poket pojok (dari sumbu poket)
    private const val SIDE_APPROACH_DEG = 48f     // sudut masuk maksimum ke poket samping
    private const val CLEARANCE_FACTOR = 0.97f    // jarak bebas minimum = 2R x faktor ini
    private const val SCRATCH_PENALTY = 45f
    // Bola putih menempel rel (pusat <= sekian radius dari rel): tembakan yang arahnya masuk ke rel itu
    // tidak realistis (stik tidak punya ruang, bola langsung memantul), jadi kandidatnya dibuang.
    private const val FROZEN_RAIL_GAP_R = 1.5f
    private const val FROZEN_RAIL_INTO_DOT = 0.35f
    // Model power: gesekan meja konstan, jadi jarak yang ditempuh bola ~ (kecepatan awal)^2 ~ power^2.
    // Bola putih harus menempuh jarak ke ghost ball, lalu bola target mendapat kecepatan ~ cos(potongan)
    // dari kecepatan bola putih dan harus menempuh jarak ke poket (plus sisa supaya masuk).
    // Angka di bawah perkiraan awal; sesuaikan dengan slider Kekuatan Otomatis di menu.
    private const val POWER_MARGIN = 0.6f             // sisa jarak bola target melewati poket (60%)
    private const val POWER_FULL_TRAVEL_WIDTHS = 4f   // jarak tempuh power 100% dalam lebar meja
    private const val POWER_MIN = 0.12f
    private const val POWER_MAX = 1.0f

    /**
     * Bola yang BOLEH disentuh pertama menurut aturan.
     *  - OPEN  : solid atau stripe, bukan bola 8 (kecuali tak ada bola lain terbaca).
     *  - SOLID : solid; bola 8 hanya kalau solid sudah habis.
     *  - STRIPE: stripe; bola 8 hanya kalau stripe sudah habis.
     * Bola dengan pola UNKNOWN (pola belum terbaca, misalnya tertutup garis atau dekat poket) hanya
     * dipakai kalau TIDAK ada bola kelompok itu yang terbaca pasti, supaya planner tidak buta tapi
     * tidak menyentuh bola lawan ketika bola yang pasti masih ada.
     * Bola 8 dikenali dari warna BLACK. Catatan: "habis" dihitung dari bola yang terbaca saat ini,
     * jadi bola yang tertutup/misdeteksi bisa membuat bola 8 tampak boleh terlalu cepat.
     */
    fun legalTargets(
        balls: List<BallState>,
        appearances: Map<Int, TargetBallAppearance>,
        group: Group
    ): Set<Int> {
        val solids = HashSet<Int>()
        val stripes = HashSet<Int>()
        val eight = HashSet<Int>()
        val unknown = HashSet<Int>()
        for (b in balls) {
            if (b.isPocketed) continue
            val app = appearances[b.number]
            when {
                app == null -> unknown.add(b.number)
                app.color == TargetBallColor.BLACK -> eight.add(b.number)
                app.pattern == TargetBallPattern.SOLID -> solids.add(b.number)
                app.pattern == TargetBallPattern.STRIPE -> stripes.add(b.number)
                else -> unknown.add(b.number)
            }
        }
        return when (group) {
            Group.OPEN -> (solids + stripes).ifEmpty { unknown }.ifEmpty { eight }
            Group.SOLID -> solids.ifEmpty { unknown }.ifEmpty { eight }
            Group.STRIPE -> stripes.ifEmpty { unknown }.ifEmpty { eight }
        }
    }

    /** Semua rencana yang lolos (jalur bersih, sudut potong dan sudut masuk poket wajar), skor tertinggi dulu. */
    fun plan(
        cue: Vec2,
        balls: List<BallState>,
        legal: Set<Int>,
        pockets: List<Vec2>,
        bounds: TableBounds,
        ballRadius: Float
    ): List<Candidate> {
        if (legal.isEmpty() || pockets.isEmpty() || ballRadius <= 0f) return emptyList()
        val live = balls.filter { !it.isPocketed }
        val diag = bounds.diagonal
        val cx = (bounds.left + bounds.right) * 0.5f
        val cy = (bounds.top + bounds.bottom) * 0.5f
        val clearance = 2f * ballRadius * CLEARANCE_FACTOR
        val out = ArrayList<Candidate>()
        val frozenGap = FROZEN_RAIL_GAP_R * ballRadius
        val frozenLeft = cue.x - bounds.left < frozenGap
        val frozenRight = bounds.right - cue.x < frozenGap
        val frozenTop = cue.y - bounds.top < frozenGap
        val frozenBottom = bounds.bottom - cue.y < frozenGap

        for (t in live) {
            if (t.number !in legal) continue
            for ((pi, pocket) in pockets.withIndex()) {
                val tp = pocket - t.position
                val dTP = tp.length()
                if (dTP < 0.8f * ballRadius) continue   // bola di ujung poket tetap boleh (tinggal disentil)
                val dir = tp.normalized()

                // Ghost ball: tempat pusat bola putih saat menyentuh bola target.
                val ghost = t.position - dir * (2f * ballRadius)
                if (ghost.x < bounds.left + ballRadius || ghost.x > bounds.right - ballRadius ||
                    ghost.y < bounds.top + ballRadius || ghost.y > bounds.bottom - ballRadius
                ) continue

                val cg = ghost - cue
                val dCG = cg.length()
                if (dCG < ballRadius) continue
                val aimDir = cg.normalized()
                if ((frozenLeft && aimDir.x < -FROZEN_RAIL_INTO_DOT) ||
                    (frozenRight && aimDir.x > FROZEN_RAIL_INTO_DOT) ||
                    (frozenTop && aimDir.y < -FROZEN_RAIL_INTO_DOT) ||
                    (frozenBottom && aimDir.y > FROZEN_RAIL_INTO_DOT)
                ) continue

                val cosCut = dot(aimDir, dir).coerceIn(-1f, 1f)
                val cutDeg = Math.toDegrees(acos(cosCut.toDouble())).toFloat()
                if (cutDeg > MAX_CUT_DEG) continue

                // Sudut masuk poket: arah bola target harus dekat dengan sumbu poket (keluar dari meja).
                val isSide = abs(pocket.x - cx) < bounds.width * 0.25f
                val axisOut = if (isSide) {
                    Vec2(0f, if (pocket.y < cy) -1f else 1f)
                } else {
                    Vec2(if (pocket.x < cx) -1f else 1f, if (pocket.y < cy) -1f else 1f).normalized()
                }
                val limit = if (isSide) SIDE_APPROACH_DEG else CORNER_APPROACH_DEG
                if (dot(dir, axisOut) < cos(Math.toRadians(limit.toDouble())).toFloat()) continue

                // Jalur bola putih -> ghost dan bola target -> poket harus bersih dari bola lain.
                var blocked = false
                for (o in live) {
                    if (o.number == t.number) continue
                    if (distPointSegment(o.position, cue, ghost) < clearance ||
                        distPointSegment(o.position, t.position, pocket) < clearance
                    ) {
                        blocked = true
                        break
                    }
                }
                if (blocked) continue

                // Risiko scratch (perkiraan kasar, tanpa spin): setelah tumbukan bola putih meluncur
                // sepanjang garis singgung; kalau garis itu lewat dekat poket, tandai berisiko.
                val perp = aimDir - dir * cosCut
                var scratch = false
                if (perp.length() > 0.12f) {
                    val tdir = perp.normalized()
                    for (q in pockets) {
                        val v = q - ghost
                        val proj = dot(v, tdir)
                        if (proj <= 0f) continue
                        val off = (v - tdir * proj).length()
                        if (off < 2.5f * ballRadius) {
                            scratch = true
                            break
                        }
                    }
                }

                val travel = (dCG + dTP) / diag
                var score = 100f
                score -= cutDeg * 0.9f
                score -= travel * 35f
                if (cutDeg > 55f) score -= (cutDeg - 55f) * 1.5f
                if (scratch) score -= SCRATCH_PENALTY

                // Jarak efektif yang harus dibayar kecepatan awal: bola putih ke ghost + bola target ke poket
                // dibagi cos^2(potongan) (potongan tipis memindahkan lebih sedikit energi ke bola target).
                val cosSq = (cosCut * cosCut).coerceAtLeast(0.12f)
                val effectiveTravel = dCG + dTP * (1f + POWER_MARGIN) / cosSq
                val fullTravel = bounds.width * POWER_FULL_TRAVEL_WIDTHS
                val power = sqrt(effectiveTravel / fullTravel).coerceIn(POWER_MIN, POWER_MAX)
                val aimDeg = Math.toDegrees(atan2(cg.y.toDouble(), cg.x.toDouble())).toFloat()

                out.add(
                    Candidate(
                        targetNumber = t.number, pocketIndex = pi, cue = cue, target = t.position,
                        pocket = pocket, ghost = ghost, ballRadius = ballRadius, aimAngleDeg = aimDeg,
                        cutDeg = cutDeg, cueToGhost = dCG, targetToPocket = dTP, scratchRisk = scratch,
                        suggestedPower = power, score = score
                    )
                )
            }
        }
        out.sortByDescending { it.score }
        return out
    }

    /** Power akhir 0..1: power dasar dikali skala kekuatan dari menu (1.0 = apa adanya). */
    fun powerFor(c: Candidate, scale: Float): Float =
        (c.suggestedPower * scale).coerceIn(POWER_MIN, POWER_MAX)

    private fun dot(a: Vec2, b: Vec2): Float = a.x * b.x + a.y * b.y

    private fun distPointSegment(p: Vec2, a: Vec2, b: Vec2): Float {
        val abx = b.x - a.x
        val aby = b.y - a.y
        val len2 = abx * abx + aby * aby
        if (len2 < 1e-6f) return (p - a).length()
        val t = (((p.x - a.x) * abx + (p.y - a.y) * aby) / len2).coerceIn(0f, 1f)
        val qx = a.x + abx * t
        val qy = a.y + aby * t
        val dx = p.x - qx
        val dy = p.y - qy
        return sqrt(dx * dx + dy * dy)
    }
}
