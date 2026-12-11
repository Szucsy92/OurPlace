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
//   • matchScore / rankHits – sorrend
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

fun townCandidates(q: String): List<TownSplit> {
    val w = q.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (w.size < 2) return emptyList()
    val out = ArrayList<TownSplit>()
    fun add(town: List<String>, rest: List<String>) {
        if (rest.isEmpty() || town.joinToString("").length < 3 || town.any { it.any(Char::isDigit) }) return
        out += TownSplit(town.joinToString(" "), rest.joinToString(" "))
    }
    add(w.take(1), w.drop(1)); add(w.takeLast(1), w.dropLast(1))
    if (w.size >= 3) { add(w.take(2), w.drop(2)); add(w.takeLast(2), w.dropLast(2)) }
    return out.distinctBy { it.town.lowercase() }
}

// ───────── Sorrend ─────────
/** Mennyire illik a találat a kereséshez (0..1): a keresés szavainak (rövidítés-változatokkal) aránya a címben / alcímben. */
fun matchScore(variants: List<String>, title: String, subtitle: String?): Double {
    val hay = " ${norm(title)} ${norm(subtitle ?: "")} "
    return variants.maxOf { v ->
        val words = norm(v).split(" ").filter { it.length > 1 }
        if (words.isEmpty()) 0.0 else words.count { hay.contains(" $it") }.toDouble() / words.size
    }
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
