// ══════════════════════════════════════════════════════════════════════════════
// OsmEdit.kt — Új hely az OpenStreetMapbe (hálózat nélküli rész)
//
// A fejlesztői fülön a saját OSM-fiókkal beküldhető pont: típus-előbeállítások (OSM-címkék), a cím címkéi,
// a beküldés XML-jei (changeset, node), PKCE (bejelentkezés kliens-titok nélkül) és a hely finomhangolása
// méterben (észak / kelet eltolás).
//
// Részei:
//   • OsmPreset / OSM_PRESETS – mit küldünk be (hivatal, katonai iroda, cég, bolt, étterem, csak cím)
//   • OsmDraft / osmTags – a beküldendő pont címkéi
//   • changesetXml / nodeXml – az OSM API 0.6 kérései
//   • pkceVerifier / pkceChallenge – OAuth2 PKCE
//   • offsetMeters – a pont eltolása méterben
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Előbeállítás: megjelenő név és a hozzá tartozó OSM-címkék. */
data class OsmPreset(val key: String, val label: String, val tags: Map<String, String>)

val OSM_PRESETS = listOf(
    OsmPreset("gov", "Hivatal / iroda", mapOf("office" to "government")),
    OsmPreset("military", "Katonai iroda / parancsnokság", mapOf("military" to "office")),
    OsmPreset("company", "Cég / iroda", mapOf("office" to "company")),
    OsmPreset("shop", "Bolt", mapOf("shop" to "yes")),
    OsmPreset("food", "Étterem / büfé", mapOf("amenity" to "restaurant")),
    OsmPreset("address", "Csak cím (házszám)", emptyMap()),
)

/** A beküldendő pont. A cím mezői üresen maradhatnak (akkor nem kerülnek be). */
data class OsmDraft(
    val lat: Double, val lng: Double, val preset: OsmPreset, val name: String,
    val street: String, val house: String, val postcode: String, val city: String, val note: String,
)

/** A pont OSM-címkéi: típus + név + cím (+ leírás). Üres mező nem kerül be. */
fun osmTags(d: OsmDraft): Map<String, String> = buildMap {
    putAll(d.preset.tags)
    d.name.trim().takeIf { it.isNotEmpty() }?.let { put("name", it) }
    d.street.trim().takeIf { it.isNotEmpty() }?.let { put("addr:street", streetCase(expandAbbrev(it))) }
    d.house.trim().takeIf { it.isNotEmpty() }?.let { put("addr:housenumber", it) }
    d.postcode.trim().takeIf { it.isNotEmpty() }?.let { put("addr:postcode", it) }
    d.city.trim().takeIf { it.isNotEmpty() }?.let { put("addr:city", it) }
    d.note.trim().takeIf { it.isNotEmpty() }?.let { put("description", it) }
}

/** XML-escape. */
private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

/** Változáscsomag (changeset) XML-je az OSM API-hoz. */
fun changesetXml(comment: String, createdBy: String): String =
    "<osm><changeset><tag k=\"created_by\" v=\"${esc(createdBy)}\"/><tag k=\"comment\" v=\"${esc(comment)}\"/>" +
        "<tag k=\"source\" v=\"survey\"/></changeset></osm>"

/** Új pont (node) XML-je a címkékkel. */
fun nodeXml(changeset: Long, lat: Double, lng: Double, tags: Map<String, String>): String =
    "<osm><node changeset=\"$changeset\" lat=\"${String.format(java.util.Locale.US, "%.7f", lat)}\" lon=\"${String.format(java.util.Locale.US, "%.7f", lng)}\">" +
        tags.entries.joinToString("") { (k, v) -> "<tag k=\"${esc(k)}\" v=\"${esc(v)}\"/>" } + "</node></osm>"

// ───────── PKCE (RFC 7636) ─────────
fun pkceVerifier(): String {
    val b = ByteArray(48); SecureRandom().nextBytes(b)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
}
/** PKCE-kihívás a kódellenőrzőből (SHA-256, Base64URL). */
fun pkceChallenge(verifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

// ───────── Finomhangolás ─────────
/** A pont eltolása [north] / [east] méterrel. */
fun offsetMeters(p: LatLng, north: Double, east: Double): LatLng =
    LatLng(p.lat + north / 111_320.0, p.lng + east / (111_320.0 * Math.cos(Math.toRadians(p.lat))))
