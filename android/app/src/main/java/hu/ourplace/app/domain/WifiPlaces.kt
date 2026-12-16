// ══════════════════════════════════════════════════════════════════════════════
// WifiPlaces.kt — Saját helyek Wi-Fi-felismerése
//
// A ponton tanult Wi-Fi-minta alapján bent a megjelenített pont a kijelölt helyen marad, akkor is, ha a GPS (pl.
// a szomszédba) elcsúszik.
//
// Részei:
//   • ApStat / WifiPrint és küszöbök
//   • learnWifi – tanítás
//   • wifiScore – egyezés (erős jelek súlyozva)
//   • WifiMatcher – felismerés hiszterézissel
//   • wifiSnap – mikor rögzítünk
//   • Szöveges forma (tárolás, napló)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.*

/*
 * Saját helyek Wi-Fi-felismerése.
 * Bent a GPS 10–25 m-t téved, és a falak miatt egy irányba húz (sokszor a szomszéd felé). A látható Wi-Fi-hozzáférési pontok
 * és jelerősségük viszont jól jellemzik a helyet, akár szobánként. Ha a telefon egy ponton tanult mintát látja, a megjelenített
 * pont ott marad, bármit mond a GPS.
 *
 * Adatvédelem: a hozzáférési pontok azonosítója (BSSID) csak telepítésenként sózott, rövidített hash-ként létezik,
 * és csak a telefonon tárolódik; más telefonon / a megosztott mérésben ugyanaz a hálózat más azonosítót kap.
 */

// ───────── Wi-Fi-ujjlenyomat és küszöbök ─────────
/** Egy hozzáférési pont a tanult mintában: átlagos jelerősség (dBm) és hányszor láttuk tanításkor. */
data class ApStat(val rssi: Double, val n: Int)

typealias WifiPrint = Map<String, ApStat>

const val WIFI_MAX_APS = 40
/** Ennél gyengébb jelet nem veszünk figyelembe (zaj, távoli hálózatok). */
const val WIFI_MIN_RSSI = -90
/** Legalább ennyi közös hálózat kell az egyezéshez (egy-két hálózat túl gyakori lehet: szolgáltatói, mobil hotspot). */
const val WIFI_MIN_COMMON = 3
/** A jelerősség-eltérés tűrése (dBm): a szomszéd házban ugyanazok a hálózatok 20–30 dBm-mel máshogy látszanak. */
const val WIFI_RSSI_SIGMA = 10.0
const val WIFI_ENTER_SCORE = 0.5
const val WIFI_EXIT_SCORE = 0.3
/** Egy-két gyenge felmérés még nem engedi el a pontot: csak ennyi egymás utáni után. */
const val WIFI_EXIT_MISSES = 3
/** Ez alatt a minta gyakorlatilag nem látszik: azonnal elengedjük. */
const val WIFI_GONE_SCORE = 0.05
/** Ennél régebbi felmérés nem számít (háttérben a rendszer ritkán mér). */
const val WIFI_STALE_MS = 3 * 60_000L
/** Ha a GPS ennél messzebb mutat a hely sugarán túl, nem a Wi-Fi-nek hiszünk (pl. elköltözött router, ugyanaz a lánc máshol). */
const val WIFI_GPS_SANITY_M = 60.0

// ───────── Tanulás és hasonlóság ─────────
/** Tanítás: a jelenlegi felmérés beolvasztása a mintába (futó átlag); több helyiségben megismételve teljesebb a minta. */
fun learnWifi(prev: WifiPrint, scan: Map<String, Int>): WifiPrint {
    val next = HashMap(prev)
    for ((id, rssi) in scan) {
        if (rssi < WIFI_MIN_RSSI) continue
        val p = next[id]
        next[id] = if (p == null) ApStat(rssi.toDouble(), 1) else ApStat((p.rssi * p.n + rssi) / (p.n + 1), min(p.n + 1, 1000))
    }
    return next.entries.sortedWith(compareByDescending<Map.Entry<String, ApStat>> { it.value.n }.thenByDescending { it.value.rssi })
        .take(WIFI_MAX_APS).associate { it.key to it.value }
}

/**
 * Egyezés 0..1: a hálózatok jelerősség-hasonlósága, az erős jelek nagyobb súllyal.
 * Súly = a hálózat erőssége (a két oldal közül az erősebb): a -40 dBm-es saját router szinte 1, a -88 dBm-es távoli hálózat ~0.
 * A csak az egyik oldalon látszó hálózat a nevezőben számít (rontja az egyezést). Így a szomszédban – ahol ugyanazok a
 * hálózatok látszanak, de 20–30 dBm-mel máshogy – alacsony a pontszám.
 */
fun wifiScore(print: WifiPrint, scan: Map<String, Int>): Double {
    if (print.isEmpty() || scan.isEmpty()) return 0.0
    val s = scan.filterValues { it >= WIFI_MIN_RSSI }
    val common = s.keys.filter { it in print }
    if (common.size < WIFI_MIN_COMMON) return 0.0
    /** Jelerősség súlya (gyenge jel kevésbé számít). */
    fun weight(rssi: Double) = ((rssi - WIFI_MIN_RSSI) / 50.0).coerceIn(0.0, 1.0)
    var num = 0.0; var den = 0.0
    val ids = (s.keys + print.keys.filter { print.getValue(it).rssi >= WIFI_MIN_RSSI }).toSet()
    for (id in ids) {
        val a = s[id]?.toDouble(); val b = print[id]?.rssi
        val w = weight(max(a ?: -200.0, b ?: -200.0))
        den += w
        if (a != null && b != null) { val d = a - b; num += w * exp(-d * d / (2 * WIFI_RSSI_SIGMA * WIFI_RSSI_SIGMA)) }
    }
    return if (den <= 0) 0.0 else min(1.0, num / den)
}

// ───────── Felismerés (melyik helyen vagyunk) ─────────
/** Felismert pont: melyik hely melyik pontján vagyunk a Wi-Fi szerint. */
data class WifiHit(val placeId: String, val spotId: String, val score: Double)

/** Másik pontra (pl. másik szobába) csak ennyivel jobb egyezésnél váltunk, hogy ne ugráljon. */
const val WIFI_SWITCH_MARGIN = 0.15

/**
 * A felismert pont hiszterézissel: belépés magas, kilépés alacsonyabb pontszámnál, hogy a határon ne villogjon.
 * Pontonként tanítható (szobák): a ház túlsó felén más a minta, ezért ott külön pontot érdemes tanítani.
 */
class WifiMatcher {
    var hit: WifiHit? = null; private set
    /** A legjobb pontszám a legutóbbi felmérésben (akkor is, ha nem érte el a küszöböt) – a felületen és a naplóban látszik. */
    var bestScore = 0.0; private set
    private var scanAt = 0L
    private var misses = 0

    /** Felismerés egy keresésből (hiszterézissel: belépés / kilépés küszöb). */
    fun update(places: List<Place>, scan: Map<String, Int>, at: Long): WifiHit? {
        scanAt = at
        val scored = places.flatMap { pl -> pl.spots.filter { it.wifi.isNotEmpty() }.map { sp -> WifiHit(pl.id, sp.id, wifiScore(sp.wifi, scan)) } }
        val best = scored.maxByOrNull { it.score }
        bestScore = best?.score ?: 0.0
        val cur = hit?.let { h -> scored.firstOrNull { it.placeId == h.placeId && it.spotId == h.spotId } }
        misses = if (cur != null && cur.score < WIFI_EXIT_SCORE) misses + 1 else 0
        hit = when {
            cur != null && cur.score >= WIFI_EXIT_SCORE ->
                if (best != null && best !== cur && best.score >= WIFI_ENTER_SCORE && best.score >= cur.score + WIFI_SWITCH_MARGIN) best else cur
            best != null && best.score >= WIFI_ENTER_SCORE -> best
            // Bent a minta magától is ingadozik: rövid gyengülésnél ne ugorjon vissza a GPS-pontra
            cur != null && cur.score >= WIFI_GONE_SCORE && misses < WIFI_EXIT_MISSES -> cur
            else -> null
        }
        return hit
    }

    /** Az aktív felismerés (ha nem elavult). */
    fun active(now: Long): WifiHit? = if (now - scanAt > WIFI_STALE_MS) null else hit
    /** Alaphelyzet. */
    fun reset() { hit = null; bestScore = 0.0; scanAt = 0; misses = 0 }
}

// ───────── Rögzítés a hely pontjára ─────────
/**
 * A megjelenítendő pont, ha a Wi-Fi felismert egy pontot: annak a kijelölt helye.
 * Nem rögzítünk, ha a telefon sétál (lépések + mozgás: hadd látszódjon a kimenet a házból), vagy ha a GPS
 * egyértelműen máshol van (a hely sugarán túl még [WIFI_GPS_SANITY_M] méterrel).
 */
fun wifiSnap(places: List<Place>, hit: WifiHit?, p: LatLng, still: Boolean, stepping: Boolean): LatLng? {
    if (hit == null || (!still && stepping)) return null
    val place = places.firstOrNull { it.id == hit.placeId } ?: return null
    val spot = place.spots.firstOrNull { it.id == hit.spotId } ?: return null
    val at = LatLng(spot.lat, spot.lng)
    return if (distanceMeters(p, at) > place.radius + WIFI_GPS_SANITY_M) null else at
}

// ───────── Tömör szöveges forma (tárolás, mérésnapló) ─────────

/** Ujjlenyomat → szöveg. */
fun encodeWifiPrint(p: WifiPrint): String = p.entries.joinToString(",") { (k, v) -> "$k:${v.rssi.roundToInt()}:${v.n}" }
/** Szöveg → ujjlenyomat. */
fun decodeWifiPrint(s: String?): WifiPrint {
    if (s.isNullOrBlank()) return emptyMap()
    return s.split(",").mapNotNull { e -> val a = e.split(":"); if (a.size != 3) null else a[1].toDoubleOrNull()?.let { r -> a[2].toIntOrNull()?.let { n -> a[0] to ApStat(r, n) } } }
        .toMap()
}
/** Keresés → szöveg. */
fun encodeScan(s: Map<String, Int>): String = s.entries.joinToString(",") { (k, v) -> "$k:$v" }
/** Szöveg → keresés. */
fun decodeScan(s: String?): Map<String, Int> {
    if (s.isNullOrBlank()) return emptyMap()
    return s.split(",").mapNotNull { e -> val a = e.split(":"); if (a.size != 2) null else a[1].toIntOrNull()?.let { a[0] to it } }.toMap()
}
