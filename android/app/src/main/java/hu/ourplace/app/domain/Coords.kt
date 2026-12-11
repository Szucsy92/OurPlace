// ══════════════════════════════════════════════════════════════════════════════
// Coords.kt — Koordináták és térképlinkek felismerése
//
// Beírt vagy megosztott szövegből úticél: tizedes fok („47.4979, 19.0402”, „47,4979 19,0402”), fok-perc-
// másodperc („47°29'52.4"N 19°02'24.7"E”), geo: URI, Google Maps-linkek (@lat,lng / q= / ll= / query= /
// destination= / !3d!4d) – a helynévvel, ha van –, Waze-linkek (ll=, és a rövid geohash-os waze.com/ul/h…).
// A rövid Google-linkeket (maps.app.goo.gl) itt csak felismerjük; a kibontásuk hálózati (data/Routing.kt). Ha a kibontott
// link nem tartalmaz koordinátát (gyakori az appból megosztott helyeknél), a helynevet adjuk vissza névkereséshez.
//
// Részei:
//   • CoordHit
//   • parseCoordinates
//   • isShortMapLink
//   • unwrapConsent / linkPlaceQuery – EU-s hozzájárulási oldal kibontása, helynév a linkből / megosztott szövegből
//   • decodeGeohash
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import java.net.URLDecoder

/** Felismert hely: koordináta és (ha a linkben volt) név. */
data class CoordHit(val lat: Double, val lng: Double, val name: String?)

private fun ok(lat: Double, lng: Double) = lat in -90.0..90.0 && lng in -180.0..180.0 && !(lat == 0.0 && lng == 0.0)
private const val NUM = "[-+]?\\d{1,3}(?:\\.\\d+)?"

/** Koordináta vagy térképlink a szövegből; null, ha nincs benne. */
fun parseCoordinates(input: String): CoordHit? {
    val raw = input.trim()
    if (raw.isEmpty()) return null
    val text = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
    val name = Regex("/maps/place/([^/@?]+)").find(text)?.groupValues?.get(1)?.replace('+', ' ')?.trim()?.takeIf { it.isNotEmpty() && parsePair(it) == null }
    fun hit(lat: Double, lng: Double) = if (ok(lat, lng)) CoordHit(lat, lng, name) else null

    // Google: a pontos hely a !3d…!4d… részben van (az @ a kamera közepe); utána q= / query= / destination= / ll= / @
    Regex("!3d($NUM)!4d($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    for (key in listOf("q", "query", "destination", "daddr", "ll", "center", "sll")) {
        Regex("[?&]$key=(?:loc:)?($NUM)\\s*,\\s*($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    }
    Regex("@($NUM),($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    Regex("^geo:($NUM),($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    // Waze rövid link: waze.com/ul/h<geohash>
    Regex("waze\\.com/ul/h([0-9b-hjkmnp-z]{5,12})").find(text)?.let { m -> decodeGeohash(m.groupValues[1]).let { (la, lo) -> hit(la, lo)?.let { return it } } }
    // Fok-perc-másodperc
    parseDms(text)?.let { (la, lo) -> return hit(la, lo) }
    // Sima számpár (link nélkül)
    if (!text.contains("://")) parsePair(text)?.let { (la, lo) -> return hit(la, lo) }
    return null
}

/** „47.4979, 19.0402” / „47.4979 19.0402” / „47,4979 19,0402” / „47,4979; 19,0402” */
private fun parsePair(t: String): Pair<Double, Double>? {
    Regex("^\\s*($NUM)\\s*[,;\\s]\\s*($NUM)\\s*$").find(t)?.let { return it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }
    Regex("^\\s*([-+]?\\d{1,3},\\d+)\\s*[;\\s]\\s*([-+]?\\d{1,3},\\d+)\\s*$").find(t)?.let {
        return it.groupValues[1].replace(',', '.').toDouble() to it.groupValues[2].replace(',', '.').toDouble() }
    return null
}

private fun parseDms(t: String): Pair<Double, Double>? {
    val re = Regex("(\\d{1,3})[°º]\\s*(\\d{1,2})['′’]\\s*(\\d{1,2}(?:[.,]\\d+)?)?(?:\"|″|'')?\\s*(Ny|[NSÉDEWK])", RegexOption.IGNORE_CASE)
    val ms = re.findAll(t).toList(); if (ms.size < 2) return null
    fun v(m: MatchResult): Pair<Double, Char> {
        val d = m.groupValues[1].toDouble() + m.groupValues[2].toDouble() / 60 + (m.groupValues[3].replace(',', '.').toDoubleOrNull() ?: 0.0) / 3600
        val h = m.groupValues[4].uppercase()
        val neg = h == "S" || h == "D" || h == "W" || h == "NY"
        val axis = if (h == "N" || h == "S" || h == "É" || h == "D") 'y' else 'x'
        return (if (neg) -d else d) to axis
    }
    val a = v(ms[0]); val b = v(ms[1])
    return if (a.second == 'y') a.first to b.first else b.first to a.first
}

/** Rövid Google Maps-link (kibontás kell: hálózati átirányítás). */
fun isShortMapLink(t: String) = Regex("https?://(maps\\.app\\.goo\\.gl|goo\\.gl/maps|g\\.co/kgs)/\\S+").containsMatchIn(t)
fun shortMapLink(t: String) = Regex("https?://(maps\\.app\\.goo\\.gl|goo\\.gl/maps|g\\.co/kgs)/\\S+").find(t)?.value

/** EU-ban a Google a hozzájárulási oldalra (consent.google.com?continue=…) irányít: a valódi cím a continue paraméterben van. */
fun unwrapConsent(url: String): String {
    if (!url.contains("consent.google.")) return url
    val c = Regex("[?&]continue=([^&]+)").find(url)?.groupValues?.get(1) ?: return url
    return runCatching { URLDecoder.decode(c, "UTF-8") }.getOrDefault(url)
}

/**
 * Helynév a (kibontott) térképlinkből – /maps/place/<név>/ vagy q=<név> –, különben a megosztott szöveg linken kívüli
 * első sora (a Google Maps a hely nevét a link elé írja). Null, ha egyik sincs.
 */
fun linkPlaceQuery(url: String?, sharedText: String? = null): String? {
    fun dec(v: String) = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v).trim()
    val u = url?.let { unwrapConsent(it) }
    val fromUrl = u?.let {
        Regex("/maps/place/([^/@?]+)").find(it)?.groupValues?.get(1)?.let(::dec)
            ?: Regex("[?&](?:q|query)=([^&]+)").find(it)?.groupValues?.get(1)?.let(::dec)
    }?.takeIf { it.isNotBlank() && parseCoordinates(it) == null }
    if (fromUrl != null) return fromUrl
    val text = sharedText?.replace(Regex("https?://\\S+"), " ")?.lines()?.map { it.trim() }?.firstOrNull { it.length >= 3 }
    return text
}

/** Geohash → (szélesség, hosszúság) a cella közepén. */
fun decodeGeohash(h: String): Pair<Double, Double> {
    val base = "0123456789bcdefghjkmnpqrstuvwxyz"
    var lat = -90.0 to 90.0; var lng = -180.0 to 180.0; var even = true
    for (c in h) {
        val v = base.indexOf(c); if (v < 0) break
        for (bit in 4 downTo 0) {
            val on = (v shr bit) and 1 == 1
            if (even) { val mid = (lng.first + lng.second) / 2; lng = if (on) mid to lng.second else lng.first to mid }
            else { val mid = (lat.first + lat.second) / 2; lat = if (on) mid to lat.second else lat.first to mid }
            even = !even
        }
    }
    return (lat.first + lat.second) / 2 to (lng.first + lng.second) / 2
}
