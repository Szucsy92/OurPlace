// ══════════════════════════════════════════════════════════════════════════════
// Favorites.kt — Kedvenc helyek, parkoló és úticél-előzmények
//
// Navigációs célok, amelyeket a tervező elsőként ajánl: Otthon, Munkahely, csillagozott helyek, a parkoló (ahova
// vissza lehet navigálni), és az előzmények (hova navigáltunk már, hányszor, mikor utoljára). A többször
// felkeresett, még nem mentett helyet a tervező felajánlja mentésre. Csak ezen a telefonon tárolódik.
//
// Részei:
//   • FavKind / Favorite / Visit
//   • recordVisit – előzmény frissítése (80 m-en belül ugyanaz a hely)
//   • rankVisits – sorrend (gyakoriság + frissesség)
//   • frequentCandidate – mentésre ajánlható gyakori hely
//   • setFavorite / removeFavorite
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.exp

/** Kedvenc fajtája (otthon, munka, csillag, parkoló…). */
enum class FavKind(val key: String, val label: String, val icon: String) {
    HOME("home", "Otthon", "house"), WORK("work", "Munkahely", "briefcase"), PARKING("parking", "Parkoló", "car"), STAR("star", "Kedvenc", "star");
    companion object { fun of(k: String?) = entries.firstOrNull { it.key == k } ?: STAR }
}

/** Mentett hely. Otthonból, munkahelyből és parkolóból egy-egy van; csillagozottból több. */
data class Favorite(val id: String, val kind: FavKind, val name: String, val lat: Double, val lng: Double, val at: Long) { val pos get() = LatLng(lat, lng) }

/** Előzmény: egy úticél, ahova már navigáltunk. `offered`: a mentést már felajánlottuk (nem kérdezzük újra). */
data class Visit(val name: String, val lat: Double, val lng: Double, val count: Int, val lastAt: Long, val offered: Boolean = false) { val pos get() = LatLng(lat, lng) }

const val SAME_PLACE_M = 80.0
const val FREQUENT_COUNT = 3

/** Előzmény rögzítése: 80 m-en belül ugyanannak számít (a név a legutóbbi), legfeljebb 60 elem. */
fun recordVisit(list: List<Visit>, name: String, at: LatLng, now: Long): List<Visit> {
    val i = list.indexOfFirst { distanceMeters(it.pos, at) < SAME_PLACE_M }
    val next = if (i >= 0) list.toMutableList().also { it[i] = it[i].copy(name = name, count = it[i].count + 1, lastAt = now) }
    else list + Visit(name, at.lat, at.lng, 1, now)
    return next.sortedByDescending { it.lastAt }.take(60)
}

/** Ajánlási sorrend: gyakoriság, a régi látogatások súlya 30 napos felezéssel csökken. */
fun rankVisits(list: List<Visit>, now: Long): List<Visit> =
    list.sortedByDescending { it.count * exp(-(now - it.lastAt) / (30 * 86_400_000.0) * 0.693) + if (now - it.lastAt < 86_400_000L) 1.0 else 0.0 }

/** Gyakori, de még nem mentett és fel nem ajánlott hely (a tervező felajánlja Otthonnak / Munkahelynek / kedvencnek). */
fun frequentCandidate(visits: List<Visit>, favs: List<Favorite>): Visit? =
    visits.filter { v -> v.count >= FREQUENT_COUNT && !v.offered && favs.none { distanceMeters(it.pos, v.pos) < SAME_PLACE_M } }.maxByOrNull { it.count }

/** Mentés: otthon / munkahely / parkoló felülírja az előzőt; kedvencből a 80 m-en belüli régit cseréli. */
fun setFavorite(list: List<Favorite>, f: Favorite): List<Favorite> =
    list.filterNot { it.id == f.id || (f.kind != FavKind.STAR && it.kind == f.kind) || (f.kind == FavKind.STAR && it.kind == FavKind.STAR && distanceMeters(it.pos, f.pos) < SAME_PLACE_M) } + f

/** Kedvenc törlése a listából. */
fun removeFavorite(list: List<Favorite>, id: String) = list.filterNot { it.id == id }
