// ══════════════════════════════════════════════════════════════════════════════
// Coords.kt — Koordináták és térképlinkek felismerése
//
// Beírt vagy megosztott szövegből úticél: tizedes fok („47.4979, 19.0402”, „47,4979 19,0402”, szövegben is), fok-perc-
// másodperc („47°29'52.4"N 19°02'24.7"E”), geo: URI, Google Maps-linkek (@lat,lng / q= / ll= / query= /
// destination= / !3d!4d) – a helynévvel, ha van –, Waze (ll=, waze.com/ul/h<geohash>), Apple Térképek (ll= / coordinate=),
// OpenStreetMap (#map=z/lat/lon, mlat/mlon), HERE (/l/lat,lon, map=lat,lon), Bing (cp=lat~lon), Mapy.cz (x/y),
// Yandex (ll=lon,lat – fordított sorrend), Sygic (coordinate|lon|lat), OsmAnd / általános lat=&lon=, Plus Code (8FVC9G8F+6X;
// a rövid alakot – „9G8F+6X Várpalota” – a hálózati réteg a település alapján egészíti ki).
// A rövid Google-linkeket (maps.app.goo.gl) itt csak felismerjük; a kibontásuk hálózati (data/Routing.kt). Ha a kibontott
// link nem tartalmaz koordinátát (gyakori az appból megosztott helyeknél), a helynevet adjuk vissza névkereséshez.
//
// Részei:
//   • CoordHit
//   • parseCoordinates
//   • isShortMapLink
//   • plusCode / decodePlusCode / recoverPlusCode – Open Location Code
//   • normalizeMapUri – app-sémák (google.navigation:, waze://, here-location://, osmand.geo:) webes alakra
//   • looksLikeLink – link vagy kód van-e a szövegben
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
    val raw = normalizeMapUri(input.trim())
    if (raw.isEmpty()) return null
    val text = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
    val name = Regex("/maps/place/([^/@?]+)").find(text)?.groupValues?.get(1)?.replace('+', ' ')?.trim()?.takeIf { it.isNotEmpty() && parsePair(it) == null }
    fun hit(lat: Double, lng: Double) = if (ok(lat, lng)) CoordHit(lat, lng, name) else null

    val host = Regex("https?://([^/?#]+)").find(text)?.groupValues?.get(1)?.lowercase() ?: ""
    // Yandex: ll= / pt= hosszúság,szélesség sorrendben
    if (host.contains("yandex")) for (key in listOf("pt", "ll", "whatshere%5Bpoint%5D", "whatshere[point]")) {
        Regex("[?&]${Regex.escape(key)}=($NUM),($NUM)").find(text)?.let { m -> hit(m.groupValues[2].toDouble(), m.groupValues[1].toDouble())?.let { return it } }
    }
    // Sygic: com.sygic.aura://coordinate|lon|lat|…
    Regex("coordinate\\|($NUM)\\|($NUM)").find(text)?.let { m -> hit(m.groupValues[2].toDouble(), m.groupValues[1].toDouble())?.let { return it } }
    // Mapy.cz / mapy.com: x = hosszúság, y = szélesség
    if (host.contains("mapy.")) {
        val x = Regex("[?&]x=($NUM)").find(text)?.groupValues?.get(1)?.toDouble(); val y = Regex("[?&]y=($NUM)").find(text)?.groupValues?.get(1)?.toDouble()
        if (x != null && y != null) hit(y, x)?.let { return it }
    }
    // OpenStreetMap: mlat/mlon (jelölő), #map=zoom/lat/lon
    run {
        val la = Regex("[?&]mlat=($NUM)").find(text)?.groupValues?.get(1)?.toDouble(); val lo = Regex("[?&]mlon=($NUM)").find(text)?.groupValues?.get(1)?.toDouble()
        if (la != null && lo != null) hit(la, lo)?.let { return it }
    }
    // Általános lat=/lon= (OsmAnd, sok más), latitude=/longitude=
    for ((a, b) in listOf("lat" to "lon", "lat" to "lng", "latitude" to "longitude")) {
        val la = Regex("[?&]$a=($NUM)").find(text)?.groupValues?.get(1)?.toDouble(); val lo = Regex("[?&]$b=($NUM)").find(text)?.groupValues?.get(1)?.toDouble()
        if (la != null && lo != null) hit(la, lo)?.let { return it }
    }
    // Bing: cp=lat~lon, sp=point.lat_lon
    Regex("[?&]cp=($NUM)~($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    Regex("point\\.($NUM)_($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    // HERE: share.here.com/l/lat,lon ; ?map=lat,lon,zoom
    Regex("here\\.com/l/($NUM),($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    // Google: a pontos hely a !3d…!4d… részben van (az @ a kamera közepe); utána q= / query= / destination= / ll= / @
    Regex("!3d($NUM)!4d($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    for (key in listOf("q", "query", "destination", "daddr", "ll", "coordinate", "center", "sll", "map", "where1", "to")) {
        Regex("[?&]$key=(?:loc:)?($NUM)\\s*,\\s*($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    }
    Regex("#map=\\d{1,2}/($NUM)/($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    Regex("@($NUM),($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    Regex("^geo:($NUM),($NUM)").find(text)?.let { m -> hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
    // Waze rövid link: waze.com/ul/h<geohash>
    Regex("waze\\.com/ul/h([0-9b-hjkmnp-z]{5,12})").find(text)?.let { m -> decodeGeohash(m.groupValues[1]).let { (la, lo) -> hit(la, lo)?.let { return it } } }
    // Fok-perc-másodperc
    parseDms(text)?.let { (la, lo) -> return hit(la, lo) }
    // Teljes Plus Code (8FVC9G8F+6X)
    plusCode(text)?.takeIf { it.full }?.let { pc -> decodePlusCode(pc.code)?.let { (la, lo) -> return hit(la, lo) } }
    // Sima számpár (link nélkül)
    if (!text.contains("://")) parsePair(text)?.let { (la, lo) -> return hit(la, lo) }
    // Számpár szöveg közepén is („Hely: 47.19876, 18.13942”) – legalább 4 tizedes, hogy ne legyen téves
    Regex("(?<![\\d.])([-+]?\\d{1,2}\\.\\d{4,})\\s*[,;]?\\s*([-+]?\\d{1,3}\\.\\d{4,})(?![\\d.])").find(text)?.let { m ->
        hit(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())?.let { return it } }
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

// ───────── Plus Code (Open Location Code) ─────────
private const val OLC = "23456789CFGHJMPQRVWX"
private val OLC_RES = doubleArrayOf(20.0, 1.0, .05, .0025, .000125)

/** Kód a szövegben; [full]: 8 jegy a + előtt (önmagában dekódolható), [locality]: a rövid kód utáni településnév. */
data class PlusCode(val code: String, val full: Boolean, val locality: String?)

fun plusCode(t: String): PlusCode? {
    val m = Regex("(?<![0-9A-Za-z])([23456789CFGHJMPQRVWXcfghjmpqrvwx]{2,8})\\+([23456789CFGHJMPQRVWXcfghjmpqrvwx]{2,3})?(?![0-9A-Za-z])").find(t) ?: return null
    val pre = m.groupValues[1].uppercase()
    if (pre.length % 2 != 0 || (pre.length < 8 && pre.length < 4)) return null
    val code = pre + "+" + m.groupValues[2].uppercase()
    val loc = t.substring(m.range.last + 1).trim().trimStart(',', ' ').takeIf { it.length >= 2 }?.split(",")?.firstOrNull()?.trim()
    return PlusCode(code, pre.length == 8, loc)
}

/** Teljes kód → a cella közepe (szélesség, hosszúság); a 10. jegy utáni finomítás nélkül (~14 m pontos). */
fun decodePlusCode(code: String): Pair<Double, Double>? {
    val c = code.uppercase().replace("+", "").trimEnd('0')
    if (c.length < 2 || c.any { it !in OLC }) return null
    var lat = -90.0; var lng = -180.0; var res = 20.0
    for (i in 0 until minOf(c.length, 10) step 2) {
        res = OLC_RES[i / 2]
        lat += OLC.indexOf(c[i]) * res
        if (i + 1 < c.length) lng += OLC.indexOf(c[i + 1]) * res
    }
    return (lat + res / 2) to (lng + res / 2)
}

/** Rövid kód (pl. 9G8F+6X) kiegészítése egy közeli ponthoz (a megnevezett település közepéhez). */
fun recoverPlusCode(short: String, refLat: Double, refLng: Double): Pair<Double, Double>? {
    val pre = short.substringBefore('+').uppercase()
    val pad = 8 - pre.length
    if (pad <= 0) return decodePlusCode(short)
    // A hivatkozási pont első [pad] jegye
    var la = refLat + 90; var lo = refLng + 180; val sb = StringBuilder()
    for (i in 0 until pad / 2) { val r = OLC_RES[i]; val a = (la / r).toInt().coerceIn(0, 19); val b = (lo / r).toInt().coerceIn(0, 19); sb.append(OLC[a]).append(OLC[b]); la -= a * r; lo -= b * r }
    var (lat, lng) = decodePlusCode(sb.toString() + short.uppercase()) ?: return null
    val res = OLC_RES[pad / 2 - 1]
    if (lat - refLat > res / 2) lat -= res else if (refLat - lat > res / 2) lat += res
    if (lng - refLng > res / 2) lng -= res else if (refLng - lng > res / 2) lng += res
    return lat to lng
}

/** Navigációs app-sémák egységesítése, hogy a link-feldolgozás egyformán kezelje őket. */
fun normalizeMapUri(t: String): String = t
    .replace(Regex("(?i)google\\.navigation:/*\\??"), "https://maps.google.com/?")
    .replace(Regex("(?i)waze://\\??"), "https://waze.com/ul?")
    .replace(Regex("(?i)(?:here-location|osmand\\.geo)://?"), "geo:")

/** Link (http, geo:, app-séma) vagy Plus Code van-e a szövegben – ilyenkor helyként értelmezzük, nem névkeresésként. */
fun looksLikeLink(t: String) = Regex("(?i)(https?://|geo:|[a-z][a-z0-9.+-]{2,}://)").containsMatchIn(t) || plusCode(t) != null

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
    if (url == null && sharedText != null && Regex("(?i)^(google\\.navigation|waze):").containsMatchIn(sharedText.trim()))
        return linkPlaceQuery(normalizeMapUri(sharedText.trim()), null)
    fun dec(v: String) = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v).trim()
    val u = url?.let { unwrapConsent(it) }
    val fromUrl = u?.let {
        Regex("/maps/place/([^/@?]+)").find(it)?.groupValues?.get(1)?.let(::dec)
            ?: Regex("[?&](?:q|query|name|address|destination|daddr|navigate_to)=([^&#]+)").find(it)?.groupValues?.get(1)?.let(::dec)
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
