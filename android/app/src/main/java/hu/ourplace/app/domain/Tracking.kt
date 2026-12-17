// ══════════════════════════════════════════════════════════════════════════════
// Tracking.kt — Nyomvonal és küldési ütem
//
// A térképen húzott nyomvonal pontjai (30 perc, 600 pont), a helyzetküldés gyakorisága és a megállás felirata.
//
// Részei:
//   • TrackPoint és állandók
//   • Küldési ütemek (az energia-módot a PowerMode.kt publishEveryMs választja) / shouldPublishLocation
//   • appendTrackPoint / clearTrackHistory
//   • stopLabel / headingFromTrack
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Nyomvonalpont. */
data class TrackPoint(val lat: Double, val lng: Double, val t: Long)

const val TRAIL_WINDOW_MS = 30L * 60 * 1000
const val TRAIL_MAX_POINTS = 600
const val PUBLISH_INTERVAL_MS = 1000L
const val HIDDEN_PUBLISH_INTERVAL_MS = 2000L
/** Pontos módban, állva ennyi időnként megy „még itt vagyok” (a nézőnél 15 mp-ig friss, a 3 mp-es ellenőrzési ütemmel is belefér). */
const val STILL_PUBLISH_INTERVAL_MS = 8000L

/** Esedékes-e küldeni (megosztás és eltelt idő szerint). */
fun shouldPublishLocation(sharing: Boolean, now: Long, lastSent: Long, intervalMs: Long = PUBLISH_INTERVAL_MS) =
    sharing && now - lastSent >= intervalMs

/** Új pont a nyomvonalhoz; azonos koordinátánál csak az időbélyeg frissül. */
fun appendTrackPoint(points: List<TrackPoint>, point: TrackPoint, now: Long): List<TrackPoint> {
    val last = points.lastOrNull()
    val next = when {
        last != null && point.t < last.t -> points
        last != null && last.lat == point.lat && last.lng == point.lng -> points.dropLast(1) + point
        else -> points + point
    }
    val cutoff = now - TRAIL_WINDOW_MS
    val trimmed = next.filterIndexed { i, p -> p.t >= cutoff || i == next.size - 1 }
    return if (trimmed.size > TRAIL_MAX_POINTS) trimmed.takeLast(TRAIL_MAX_POINTS) else trimmed
}

/** Nyomvonal törlése (az utolsó pont marad). */
fun clearTrackHistory(points: List<TrackPoint>): List<TrackPoint> = points.takeLast(1)

/** Rövid felirat a megállás idejéről; üres, ha nincs megállás (a webes `stopLabel` portja). */
fun stopLabel(since: Long?, now: Long, moving: Boolean = false): String {
    if (moving) return "mozgásban"
    if (since == null) return ""
    val minutes = (maxOf(0L, now - since) / 60000).toInt()
    if (minutes < 1) return "most állt meg"
    if (minutes < 60) return "$minutes perce"
    val hours = minutes / 60
    if (hours < 24) return "$hours órája"
    return "${hours / 24} napja"
}

/** Haladási irány a nyomvonalból. */
fun headingFromTrack(points: List<TrackPoint>): Double? = headingFromTrack(points.map { LatLng(it.lat, it.lng) })
