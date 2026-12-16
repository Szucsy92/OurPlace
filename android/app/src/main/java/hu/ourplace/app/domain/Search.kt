// ══════════════════════════════════════════════════════════════════════════════
// Search.kt — Helykeresés szövegkezelése (hálózat nélkül)
//
// A begépelt keresés változatai (rövidítések: „Magyar Honvédség” ↔ „MH”, „körút” ↔ „krt.” …), a településnév
// kiemelése a keresésből (pl. „várpalota magyar honvédség” → Várpalota + „magyar honvédség”), és a találatok
// sorrendje: a megnevezett település találatai előre, azon belül a szöveghez jobban illők.
//
// Részei:
//   • norm – ékezet- és kisbetű-független alak
//   • ABBREVIATIONS / queryVariants – rövidítések oda-vissza
//   • townCandidates – lehetséges településnév az elején / végén
//   • expandAbbrev / AddressQuery / parseAddress – magyar cím felismerése („Várpalota, Árpád u. 1, 8100”)
//   • houseNo / estimateHouse – hiányzó házszám becslése az utca ismert házszámaiból
//   • streetCase / streetStart – utcanév nagybetűsítése, az utca eleje (1-es házszám) a település közepéhez közelebbi végén
//   • nameCandidates – hosszú név rövidítése, ha arra nincs találat („… Parancsnokság” → „… Csapatgyakorlótér”)
//   • matchScore / rankHits – sorrend (szavanként, ékezet nélkül, 1 elírást tűrve)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import java.text.Normalizer

/** Ékezet nélküli, kisbetűs, egyszerű szóközös alak (összehasonlításhoz). */
fun norm(s: String): String =
    Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^a-z0-9]+"), " ").trim()

// ───────── Rövidítések ─────────
/** Hosszú alak → rövid alak (mindkét irányba alkalmazzuk; ékezet nélkül, kisbetűvel). */
val ABBREVIATIONS = listOf(
    "magyar honvedseg" to "mh",
    "korut" to "krt",
    "altalanos iskola" to "alt isk",
)

/**
 * A keresés változatai: az eredeti, valamint rövidítve / kibontva (legfeljebb 3). Pl. „magyar honvédség” → „MH”,
 * „MH laktanya” → „magyar honvédség laktanya”.
 */
fun queryVariants(q: String): List<String> {
    val base = q.trim().replace(Regex("\\s+"), " ")
    val out = linkedSetOf(base)
    val n = " ${norm(base)} "
    for ((long, short) in ABBREVIATIONS) {
        val l = " ${norm(long)} "; val sh = " ${norm(short)} "
        if (n.contains(l)) out += n.replace(l, sh).trim()
        else if (n.contains(sh)) out += n.replace(sh, l).trim()
        if (out.size >= 3) break
    }
    return out.toList()
}

// ───────── Településnév a keresésben ─────────
/** Település a keresés elején vagy végén (1–2 szó) és a maradék keresés; a hálózati réteg ellenőrzi, valódi település-e. */
data class TownSplit(val town: String, val rest: String)

/** A keresés lehetséges felbontásai település + maradék szerint. */
fun townCandidates(q: String): List<TownSplit> {
    val w = q.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (w.size < 2) return emptyList()
    val out = ArrayList<TownSplit>()
    /** Egy felbontás hozzáadása. */
    fun add(town: List<String>, rest: List<String>) {
        if (rest.isEmpty() || town.joinToString("").length < 3 || town.any { it.any(Char::isDigit) }) return
        out += TownSplit(town.joinToString(" "), rest.joinToString(" "))
    }
    add(w.take(1), w.drop(1)); add(w.takeLast(1), w.dropLast(1))
    if (w.size >= 3) { add(w.take(2), w.drop(2)); add(w.takeLast(2), w.dropLast(2)) }
    return out.distinctBy { it.town.lowercase() }
}

// ───────── Magyar cím ─────────
/** Közterület-rövidítések kibontása: „Árpád u. 1” → „Árpád utca 1”. */
private val STREET_ABBR = listOf("u" to "utca", "krt" to "körút", "ltp" to "lakótelep", "rkp" to "rakpart", "stny" to "sétány", "sgt" to "sugárút", "hrsz" to "")
/** Rövidítések kibontása (u. → utca, krt → körút…). */
fun expandAbbrev(s: String): String {
    var out = s
    for ((a, b) in STREET_ABBR) out = out.replace(Regex("(?i)(?<=\\s|^)$a\\.?(?=\\s|,|$|\\d)"), b)
    return out.replace(Regex("\\s+"), " ").trim()
}

private const val STREET_TYPES = "utca|út|útja|tér|tere|körút|sor|köz|sétány|fasor|lakótelep|rakpart|park|dűlő|liget|körönd|udvar|lejtő|sugárút|határút|telep|kert|part|árok|domb|hegy|lépcső|átjáró|kapu|major|tanya"

/**
 * Felismert cím: utca (típussal, pl. „Árpád utca”), házszám, irányítószám, település, és ami még a keresésben volt
 * (pl. intézménynév). Null, ha nincs benne utca-típusú rész.
 */
data class AddressQuery(val street: String, val house: String?, val postcode: String?, val town: String?, val extra: String?) {
    /** Szabad szöveges alak a kereséshez: „Árpád utca 1, Várpalota” / „Árpád utca 1 8100”. */
    val text: String get() = listOfNotNull(listOfNotNull(street, house).joinToString(" "), town ?: postcode).joinToString(", ")
}

/** Magyar cím felismerése (irányítószám, település, utca, házszám). */
fun parseAddress(q: String): AddressQuery? {
    val parts = expandAbbrev(q).split(",").map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    var street: String? = null; var house: String? = null; var postcode: String? = null; var town: String? = null
    val rest = ArrayList<String>()
    val streetRe = Regex("(?i)^(.*?\\S)\\s+($STREET_TYPES)\\b\\.?\\s*(\\d+(?:[/-]?[a-zA-Z0-9]{1,3})?)?\\.?(?:\\s+([\\p{L}][\\p{L} -]{1,40}))?$")
    var tail: String? = null
    for (raw in parts) {
        var p = raw
        // irányítószám (4 jegy, 1000–9999) a rész elején / végén, mellette akár a település: „8100 Várpalota”
        Regex("(?<!\\d)([1-9]\\d{3})(?!\\d)").find(p)?.let { m ->
            if (postcode == null && (m.range.first == 0 || m.range.last == p.length - 1)) { postcode = m.value; p = p.removeRange(m.range).trim() }
        }
        if (p.isEmpty()) continue
        val sm = if (street == null) streetRe.find(p) else null
        if (sm != null) {
            // a rész eleje lehet település is („Várpalota Árpád utca 1”) – ezt a település-felismerés nem tudja szétválasztani, marad az utcanévben
            street = "${sm.groupValues[1]} ${sm.groupValues[2].lowercase()}"; house = sm.groupValues[3].ifEmpty { null }
            tail = sm.groupValues[4].trim().ifEmpty { null }   // „Kossuth tér 3/A Veszprém” → Veszprém
        } else rest += p
    }
    if (street == null) return null
    // Település: a rövid (legfeljebb 2 szavas, szám nélküli) rész; a többi az „extra” (pl. intézménynév)
    town = rest.firstOrNull { it.split(" ").size <= 2 && it.none(Char::isDigit) } ?: tail
    val extra = rest.filter { it != town }.joinToString(", ").ifEmpty { null }
    return AddressQuery(street!!, house, postcode, town, extra)
}

// ───────── Hiányzó házszám becslése ─────────
/** „3/A” → 3; null, ha nem számmal kezdődik. */
fun houseNo(h: String?): Int? = h?.trim()?.takeWhile(Char::isDigit)?.toIntOrNull()

/**
 * A keresett házszám becsült helye az utca ismert házaiból (az OSM-ben sok magyar házszám hiányzik): ugyanazon az
 * oldalon (páros / páratlan) a két szomszéd közé arányosan; ha csak az egyik irányban van ház, a legközelebbi kettőből
 * továbbvezetve (legfeljebb egy házköznyit), egyetlen háznál annak helyére. Null, ha nincs ismert ház.
 * @return becsült pont és a viszonyítási házszám(ok) szövege („3–7 között”, „a 3-as mellett”)
 */
fun estimateHouse(target: Int, known: List<Pair<Int, LatLng>>): Pair<LatLng, String>? {
    if (known.isEmpty()) return null
    known.firstOrNull { it.first == target }?.let { return it.second to "" }
    val side = known.filter { it.first % 2 == target % 2 }.ifEmpty { known }.sortedBy { it.first }
    val lo = side.lastOrNull { it.first < target }; val hi = side.firstOrNull { it.first > target }
    /** Pont két pont között (t: 0..1). */
    fun lerp(a: LatLng, b: LatLng, t: Double) = LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
    if (lo != null && hi != null) {
        val t = (target - lo.first).toDouble() / (hi.first - lo.first)
        return lerp(lo.second, hi.second, t) to "${lo.first}–${hi.first} között"
    }
    val near = lo ?: hi!!
    val sameDir = if (lo != null) side.filter { it.first < near.first }.lastOrNull() else side.firstOrNull { it.first > near.first }
    if (sameDir == null) return near.second to "a ${near.first}${numberSuffix(near.first)} mellett"
    // két ismert házból továbbvezetve: near + (near − másik) · (lépések), legfeljebb 1 házköznyi
    val t = (Math.abs(target - near.first).toDouble() / Math.abs(near.first - sameDir.first)).coerceAtMost(1.0)
    return lerp(near.second, LatLng(2 * near.second.lat - sameDir.second.lat, 2 * near.second.lng - sameDir.second.lng), t) to
        "a ${near.first}${numberSuffix(near.first)} mellett"
}

/** „árpád utca” → „Árpád utca”, „kossuth lajos utca” → „Kossuth Lajos utca” (a közterület-típus kisbetűs marad). */
fun streetCase(s: String): String {
    val w = s.trim().split(Regex("\\s+"))
    return w.mapIndexed { i, x -> if (i == w.lastIndex && w.size > 1) x.lowercase() else x.replaceFirstChar { it.uppercase() } }.joinToString(" ")
}

/**
 * Az utca eleje: a magyar házszámozás a település központjához közelebbi végén kezdődik. Az utca szakaszainak
 * végpontjai közül a központhoz legközelebbi.
 */
fun streetStart(ways: List<List<LatLng>>, center: LatLng): LatLng? =
    ways.flatMap { w -> listOfNotNull(w.firstOrNull(), w.lastOrNull()) }.minByOrNull { distanceMeters(it, center) }

/** „3” → „-as”, „5” → „-ös”, „1” → „-es” (házszám-melléknév). */
private fun numberSuffix(n: Int): String {
    val d = n % 10; val tens = (n / 10) % 10
    return "-" + when {
        d == 0 && tens == 0 -> if (n % 1000 == 0) "es" else "as"
        d == 0 -> when (tens) { 1, 4, 5, 7, 9 -> "es"; 2, 3, 8 -> "as"; else -> "as" }
        d == 3 || d == 8 -> "as"; d == 5 -> "ös"; d == 6 -> "os"; else -> "es"
    }
}

// ───────── Hosszú nevek rövidítése ─────────
/** Szavak, amelyek a térképen ritkán szerepelnek a hely nevében (iroda, cégforma, épületrész). */
private val GENERIC_WORDS = setOf("parancsnoksag", "kft", "zrt", "bt", "nyrt", "kht", "telephely", "bejarat", "porta", "recepcio",
    "iroda", "irodaja", "szekhely", "epulet", "foepulet", "kozpont", "reszleg", "osztaly")

/**
 * A név egyre rövidebb változatai: előbb az általános szavak (Parancsnokság, Kft…) nélkül, aztán a végéről szavanként,
 * legalább 2 szóig. Az elsőt (a teljes nevet) is tartalmazza; legfeljebb 4.
 */
fun nameCandidates(name: String): List<String> {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val out = linkedSetOf(words.joinToString(" "))
    val core = words.filter { norm(it) !in GENERIC_WORDS }
    if (core.isNotEmpty()) out += core.joinToString(" ")
    var w = core
    while (w.size > 2 && out.size < 4) { w = w.dropLast(1); out += w.joinToString(" ") }
    return out.filter { it.isNotBlank() }.take(4)
}

// ───────── Sorrend ─────────
/** Mennyire illik a találat a kereséshez (0..1): a keresés szavainak (rövidítés-változatokkal) aránya a címben / alcímben. */
fun matchScore(variants: List<String>, title: String, subtitle: String?): Double {
    val hay = " ${norm(title)} ${norm(subtitle ?: "")} "
    val hayWords = hay.trim().split(" ")
    // Egy szó egyezik, ha a cím egy szava így kezdődik, vagy (5+ betűnél) legfeljebb 1 elírással azonos
    fun hit(w: String) = hay.contains(" $w") || (w.length >= 5 && hayWords.any { h -> Math.abs(h.length - w.length) <= 1 && editDistance(h, w) <= 1 })
    return variants.maxOf { v ->
        val words = norm(v).split(" ").filter { it.length > 1 }
        if (words.isEmpty()) 0.0 else words.count(::hit).toDouble() / words.size
    }
}

/** Levenshtein-távolság (rövid szavakra). */
fun editDistance(a: String, b: String): Int {
    val d = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        var prev = d[0]; d[0] = i
        for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
    }
    return d[b.length]
}

/**
 * Sorrend: a megnevezett település (ha van) közelében lévők előre (15 km-en belül), azon belül a jobban illők;
 * egyébként a jobban illők, végül a beérkezés sorrendje (a kereső saját fontossága).
 */
fun <T> rankHits(hits: List<T>, variants: List<String>, town: LatLng?, title: (T) -> String, subtitle: (T) -> String?, pos: (T) -> LatLng): List<T> =
    hits.withIndex().sortedWith(compareByDescending<IndexedValue<T>> { h ->
        if (town != null && distanceMeters(town, pos(h.value)) < 15_000) 1 else 0
    }.thenByDescending { h -> (matchScore(variants, title(h.value), subtitle(h.value)) * 4).toInt() }
        .thenBy { it.index }).map { it.value }
