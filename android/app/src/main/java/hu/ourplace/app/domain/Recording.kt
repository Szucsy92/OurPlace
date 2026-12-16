// ══════════════════════════════════════════════════════════════════════════════
// Recording.kt — Rögzített útvonal
//
// Egy rögzítés adatai és számításai: pontok hozzáadása zajszűréssel, időtartam, átlagsebesség, egyszerűsítés
// mentéshez.
//
// Részei:
//   • Recording és korlátok
//   • withPoint / finish / durationMs / avgKmh
//   • formatMeters / formatKmh / formatDuration
//   • simplifyTrack (Douglas–Peucker)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import java.util.Locale

/**
 * Rögzített útvonal (a „Útvonal rögzítése” funkció): ugyanazon személy pontjai az indítástól a leállításig.
 * A megtett távolságot menet közben összegezzük (distanceM), így az egyszerűsítés / ritkítás után sem változik.
 */
data class Recording(
    val id: String, val personId: String, val name: String, val avatar: String?, val color: String,
    val startedAt: Long, val endedAt: Long? = null, val points: List<TrackPoint> = emptyList(),
    val distanceM: Double = 0.0, val saved: Boolean = false,
) {
    val active get() = endedAt == null
}

/** Ennél közelebbi új pontot nem fűzünk hozzá: a GPS-zaj ne „hízlalja” a megtett távolságot. */
const val REC_MIN_STEP_M = 3.0
const val REC_MAX_POINTS = 20_000
const val REC_SAVE_MAX_POINTS = 1_500
const val MAX_SAVED_RECORDINGS = 100

/** Pont hozzáadása a rögzítéshez (távolság, sebesség frissítése). */
fun Recording.withPoint(p: TrackPoint): Recording {
    val last = points.lastOrNull() ?: return copy(points = listOf(p))
    if (p.t <= last.t) return this
    val d = distanceMeters(LatLng(last.lat, last.lng), LatLng(p.lat, p.lng))
    if (d < REC_MIN_STEP_M) return this
    val base = if (points.size >= REC_MAX_POINTS) points.filterIndexed { i, _ -> i % 2 == 0 } else points
    return copy(points = base + p, distanceM = distanceM + d)
}

/** Rögzítés lezárása. */
fun Recording.finish(now: Long): Recording = if (endedAt != null) this else copy(endedAt = maxOf(now, startedAt))

/** A rögzítés hossza. */
fun Recording.durationMs(now: Long): Long = maxOf(0L, (endedAt ?: now) - startedAt)

/** Átlagsebesség km/h-ban a teljes eltelt időre vetítve (az állással együtt); túl rövid idő / út esetén null. */
fun Recording.avgKmh(now: Long): Double? {
    val ms = durationMs(now)
    if (ms < 5_000 || distanceM <= 0.0) return null
    return distanceM / (ms / 1000.0) * 3.6
}

/** Távolság szövegesen (m / km). */
fun formatMeters(m: Double): String =
    if (m < 1000) "${Math.round(m)} m" else String.format(Locale.US, "%.2f km", m / 1000).replace('.', ',')

/** Sebesség szövegesen. */
fun formatKmh(k: Double?): String = if (k == null) "–" else String.format(Locale.US, "%.1f km/h", k).replace('.', ',')

/** Időtartam szövegesen. */
fun formatDuration(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return when {
        h > 0 -> "$h ó ${"%02d".format(m)} p"
        m > 0 -> "$m p ${"%02d".format(sec)} mp"
        else -> "$sec mp"
    }
}

/** Douglas–Peucker (iteratív) + egyenletes ritkítás: a mentett fájl mérete korlátos marad, a vonal alakja megmarad. */
fun simplifyTrack(points: List<TrackPoint>, maxPoints: Int = REC_SAVE_MAX_POINTS, epsilonM: Double = 2.0): List<TrackPoint> {
    if (points.size <= 2) return points
    val lat0 = Math.toRadians(points.first().lat)
    val kx = 111_320.0 * Math.cos(lat0); val ky = 110_540.0
    val xs = DoubleArray(points.size) { points[it].lng * kx }; val ys = DoubleArray(points.size) { points[it].lat * ky }
    val keep = BooleanArray(points.size); keep[0] = true; keep[points.size - 1] = true
    val stack = ArrayDeque<IntArray>(); stack.addLast(intArrayOf(0, points.size - 1))
    while (stack.isNotEmpty()) {
        val (a, b) = stack.removeLast()
        var far = -1; var farD = epsilonM
        val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]; val len2 = dx * dx + dy * dy
        for (i in a + 1 until b) {
            val t = if (len2 == 0.0) 0.0 else (((xs[i] - xs[a]) * dx + (ys[i] - ys[a]) * dy) / len2).coerceIn(0.0, 1.0)
            val px = xs[a] + t * dx - xs[i]; val py = ys[a] + t * dy - ys[i]
            val d = Math.sqrt(px * px + py * py)
            if (d > farD) { farD = d; far = i }
        }
        if (far >= 0) { keep[far] = true; stack.addLast(intArrayOf(a, far)); stack.addLast(intArrayOf(far, b)) }
    }
    val out = points.filterIndexed { i, _ -> keep[i] }
    if (out.size <= maxPoints) return out
    val step = out.size.toDouble() / maxPoints
    return List(maxPoints) { out[minOf(out.size - 1, (it * step).toInt())] }.dropLast(1) + out.last()
}
