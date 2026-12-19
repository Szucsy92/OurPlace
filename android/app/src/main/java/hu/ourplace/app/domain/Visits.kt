// ══════════════════════════════════════════════════════════════════════════════
// Visits.kt — Tartózkodások: érkezés és indulás bármely helyen (nem csak a mentett helyeken)
//
// A saját telefon követi, hol tartózkodik: bárhol, ahol legalább 5 percig 100 m-en belül marad, az egy tartózkodás (az
// érkezés ideje az első ott mért pont). Mentett helyen (Otthon, Munkahely…) a hely nevével, a Wi-Fi-felismerés elsőbbségével.
// Az indulás: követés közben 60 mp-ig tartósan kint (vagy 500 m-nél nagyobb ugrás), ritka mérésnél (kikapcsolt megosztás:
// Wi-Fi-váltás, 30 percenként) az első kinti pont. Ilyenkor az időpontok a Wi-Fi elvesztéséből / visszatéréséből jönnek,
// ha azok a két mérés közé esnek; különben becsültek („~”). A társak a mostani és az előző tartózkodást kapják (lekéréskor is).
// Tiszta Kotlin, egységtesztelhető.
//
// Részei:
//   • Küszöbök
//   • PlaceVisit – a régi (csak mentett helyes) üzenetformátum, a régebbi verziókhoz
//   • StayInfo / StayState – egy tartózkodás, és a követő állapota (mostani vagy jelölt hely + az előző tartózkodás); jelenlét
//     mérés nélkül (presentAt / verifiedAt: ugyanaz a Wi-Fi, nem mozdult)
//   • savedPlaceAt – melyik mentett helyen van egy pont
//   • updateVisits – egy mért pont feldolgozása
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

// ───────── Küszöbök ─────────
/** Egy helyen tartózkodás sugara (a GPS-szórás bent 20–50 m; pontatlanabb pontnál a pontosság kétszerese). */
const val VISIT_RADIUS_M = 100.0
/** Ennyi ott töltött idő után tartózkodás (a piros lámpa, a rövid megállás nem az). */
const val ARRIVE_MS = 5 * 60_000L
/** Követés közben ennyi ideig tartósan kint: elindult (egy kiugró GPS-pont nem indulás). */
const val LEAVE_CONFIRM_MS = 60_000L
/** Ennél ritkább mérések között az idők becsültek (kikapcsolt megosztás: csak egy-egy ellenőrzés). */
const val SPARSE_GAP_MS = 10 * 60_000L
/** Ekkora ugrás azonnal indulás (pl. az első pont egy hosszabb szünet után). */
const val FAR_JUMP_M = 500.0
/** Ennél pontatlanabb pont nem dönt. */
const val VISIT_MAX_ACC_M = 150.0
/** A mentett hely sugarán túl ennyi ráhagyás (GPS-ugrás ne vigye ki). */
const val PLACE_MARGIN_M = 10.0
/** Ennyire friss itt mérés még önmagában bizonyítja, hogy most is itt vagyunk. */
const val PRESENT_FRESH_MS = 60_000L

// ───────── Üzenetformátumok ─────────
/** A régebbi verziók formátuma: csak mentett helyen tartózkodás (név, mióta, mikor ment el). */
data class PlaceVisit(val name: String, val since: Long, val left: Long? = null)

/**
 * Egy tartózkodás: hol (középpont), mióta, meddig (ha már elment), a mentett hely neve (ha az), és hogy az érkezés / indulás
 * ideje becsült-e (ritka mérés: „legkésőbb ekkor érkezett” / „legkorábban ekkor indult”).
 */
data class StayInfo(val lat: Double, val lng: Double, val since: Long, val left: Long? = null, val name: String? = null,
                 val approx: Boolean = false, val leftApprox: Boolean = false)

/**
 * A követő állapota: a mostani (vagy még csak jelölt) hely középpontja, a mentett hely azonosítója / neve, mióta van itt, mikor
 * mértük itt utoljára, mikor mértünk utoljára bármit, megerősített-e (legalább [ARRIVE_MS] óta itt), mióta van kint (indulás
 * közben), és az előző tartózkodás.
 */
data class StayState(
    val lat: Double, val lng: Double, val placeId: String?, val name: String?,
    val since: Long, val lastNear: Long, val lastObs: Long,
    val confirmed: Boolean = false, val approx: Boolean = false, val outsideSince: Long? = null,
    val prev: StayInfo? = null,
) {
    /** A mostani tartózkodás (csak ha megerősített). */
    fun current(): StayInfo? = if (confirmed) StayInfo(lat, lng, since, null, name, approx) else null

    /**
     * Mérés nélkül is igazolt jelenlét (ugyanazon a Wi-Fi-n maradt, vagy a telefon azóta nem mozdult): a megerősített
     * tartózkodás [t]-kor is ott mértnek számít. Így egy későbbi indulás ideje sem csúszik vissza a régi utolsó mérésre.
     */
    fun presentAt(t: Long): StayState = if (confirmed && outsideSince == null) copy(lastNear = maxOf(lastNear, t), lastObs = maxOf(lastObs, t)) else this

    /**
     * Most ([now]) is itt vagyunk-e mérés nélkül: megerősített tartózkodás, és [measuredNear]-kor (az utolsó VALÓDI itt mérés,
     * 0 = ebben a futásban még nem mértünk itt) óta: alig telt el idő (≤ 1 perc), vagy azóta ugyanazon a Wi-Fi-n vagyunk
     * megszakítás nélkül ([wifiSince], 0 = nem Wi-Fi), vagy azóta nem jött mozgásjel ([quietSince], 0 = nem figyeltük).
     * Nem a [lastNear]-hez mérünk: azt a mérés nélküli igazolás is előre viszi, így a bizonyítékok egymást láncolnák, és
     * a régi hely akkor is „igazolt” maradna, amikor már rég úton vagyunk.
     */
    fun verifiedAt(now: Long, wifiSince: Long, quietSince: Long, measuredNear: Long): Boolean = confirmed && outsideSince == null && measuredNear > 0L &&
        (now - measuredNear <= PRESENT_FRESH_MS || (wifiSince != 0L && wifiSince <= measuredNear) || (quietSince != 0L && quietSince <= measuredNear))

    /** A régi formátum (régebbi verziójú társaknak): mentett helyen most, vagy az onnan indulás. */
    fun legacyPlace(): PlaceVisit? = when {
        confirmed && name != null -> PlaceVisit(name, since)
        prev?.name != null && prev.left != null -> PlaceVisit(prev.name, prev.since, prev.left)
        else -> null
    }
}

// ───────── Mentett helyek ─────────
/** Melyik mentett helyen van a pont (a Wi-Fi-felismerés elsőbbséggel). */
fun savedPlaceAt(places: List<Place>, p: LatLng, wifiPlaceId: String?): Place? =
    places.firstOrNull { it.id == wifiPlaceId }
        ?: places.firstOrNull { pl -> pl.spots.any { distanceMeters(p, LatLng(it.lat, it.lng)) <= pl.radius + PLACE_MARGIN_M } }

// ───────── Egy pont feldolgozása ─────────
/**
 * Egy mért pont: [acc] pontosság (m), [t] idő. [leftHint] / [arriveHint]: a Wi-Fi elvesztésének / visszatérésének ideje (0 = nincs);
 * ritka mérésnél ezek adják az indulás / érkezés idejét, ha a két mérés közé esnek.
 */
fun updateVisits(s: StayState?, places: List<Place>, p: LatLng, acc: Double?, t: Long, wifiPlaceId: String? = null,
                 leftHint: Long = 0L, arriveHint: Long = 0L): StayState? {
    if ((acc ?: 0.0) > VISIT_MAX_ACC_M) return s
    val here = savedPlaceAt(places, p, wifiPlaceId)

    /** Új (jelölt) tartózkodás itt. [gapFrom]: az előző mérés ideje (null = az első mérés). Ritka mérés után az érkezés becsült,
     *  hacsak a Wi-Fi visszatérése nem esik a két mérés közé (mentett helyen ez azonnal meg is erősíti). */
    fun fresh(prev: StayInfo?, gapFrom: Long?): StayState {
        val sparse = gapFrom == null || t - gapFrom >= SPARSE_GAP_MS
        val hinted = gapFrom != null && arriveHint > gapFrom && arriveHint <= t
        val since = if (hinted) arriveHint else t
        return StayState(p.lat, p.lng, here?.id, here?.name, since, t, t,
            confirmed = hinted && here != null, approx = sparse && !hinted, prev = prev)
    }
    if (s == null) return fresh(null, null)

    val d = distanceMeters(LatLng(s.lat, s.lng), p)
    val r = maxOf(VISIT_RADIUS_M, (acc ?: 30.0) * 2)
    val near = when {
        here != null -> here.id == s.placeId        // mentett helyen: ugyanaz a hely-e
        s.placeId != null -> d <= r                 // mentett helyen voltunk, a pont kicsit kívül: GPS-szórás
        else -> d <= r
    }
    if (near) {
        val conf = s.confirmed || t - s.since >= ARRIVE_MS
        return s.copy(lastNear = t, lastObs = t, confirmed = conf, outsideSince = null, name = here?.name ?: s.name)
    }
    // Még csak jelölt hely (úton vagyunk, vagy rövid megállás): a jelölt továbblép, az előző tartózkodás marad
    if (!s.confirmed) return fresh(s.prev, s.lastObs)
    val sparse = t - s.lastObs >= SPARSE_GAP_MS
    val out = s.outsideSince ?: t
    val depart = sparse || d >= FAR_JUMP_M || t - out >= LEAVE_CONFIRM_MS
    if (!depart) return s.copy(lastObs = t, outsideSince = out)
    // Indulás ideje: a Wi-Fi elvesztése, ha az utolsó bent mért pont és az első kinti közé esik; követés közben az első kinti
    // pont; ritka mérésnél különben az utolsó bent mért pont (becsült: legkorábban ekkor indult)
    val firstOut = if (sparse) t else out
    val (left, leftApprox) = when {
        leftHint > s.lastNear && leftHint <= firstOut -> leftHint to false
        !sparse -> out to false
        else -> s.lastNear to true
    }
    return fresh(StayInfo(s.lat, s.lng, s.since, left, s.name, s.approx, leftApprox), s.lastObs)
}
