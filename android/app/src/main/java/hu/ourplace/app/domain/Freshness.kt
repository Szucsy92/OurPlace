// ══════════════════════════════════════════════════════════════════════════════
// Freshness.kt — Helyzet frissessége
//
// Melyik mérés számít frissnek, és mit kapjon egy újonnan csatlakozó társ (friss mérés, „megosztás leállt”, vagy
// semmi).
//
// Részei:
//   • freshLocation
//   • Announcement / announcement
//   • acceptMeasurement
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

const val LOCATION_FRESH_MS = 15000L

/** Az ismételt küldés az eredeti mérési időt őrzi; elavult mérést sosem álcázunk frissnek. */
fun freshLocation(m: LocationMessage?, now: Long): LocationMessage? =
    if (m != null && now - m.t <= LOCATION_FRESH_MS && m.t <= now + 60000) m else null

/**
 * Mit küldjünk újonnan csatlakozónak: Absent = ne küldjünk semmit (a megosztás be van kapcsolva, de a mérés elavult),
 * Send(null) = „a megosztás leállt”, Send(msg) = friss mérés.
 */
sealed class Announcement { object Absent : Announcement(); data class Send(val msg: LocationMessage?) : Announcement() }

/** Mit kapjon az új társ: friss helyzet, „nem oszt meg”, vagy semmit (elavult). */
fun announcement(latest: LocationMessage?, now: Long): Announcement {
    if (latest == null) return Announcement.Send(null)
    val f = freshLocation(latest, now) ?: return Announcement.Absent
    return Announcement.Send(f)
}

/** Újabb-e a mérés az eddigi legutóbbinál (a késve érkező régi nem írja felül). */
fun acceptMeasurement(previous: Long?, m: LocationMessage): Boolean = previous == null || m.t > previous
