// ══════════════════════════════════════════════════════════════════════════════
// Training.kt — Betanított útvonalak (tiszta logika)
//
// Navigáció közben a „Betanítás” gombbal rögzítjük, merre haladtunk a tervezett útvonaltól eltérően ugyanahhoz az úticélhoz.
// A mentett bejegyzés az úticélt, az eredeti tervezett útvonalat ÉS a betanított (megtett) útvonalat is tartalmazza, hogy
// vizsgálatkor összevethető legyen. A következő tervezésnél, ha a tervezett út a betanított szakasz kezdetén áthalad,
// a tervező a betanított szakaszon át számol (átmenő pontokkal), a saját tervét pedig alternatívaként meghagyja.
// Minden adat csak ezen a telefonon marad (a társaknak nem megy ki).
//
// Részei:
//   • TrainedRoute – egy mentett bejegyzés
//   • trainedToJson / trainedFromJson – tárolás (polyline6-ba sűrítve)
//   • pathLengthM / sampleVia – hossz, átmenő pontok mintavételezése a betanított útból
//   • matchTrained – melyik betanított szakasz illik az új tervhez
//   • trainedCopyFull / trainedCopySegment – vágólapra másolható szöveg (JSON)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** A betanítás színe a térképen és a gombon. */
const val TRAIN_HEX = "#FFD60A"

/**
 * Egy betanított útvonal. `planned`: az eredeti (a betanítás kezdetén érvényes) tervezett útvonal teljes alakja;
 * `driven`: a betanítás alatt ténylegesen megtett út; `plannedFrom` / `plannedTo`: a betanított szakasz kezdő- és végpontjának
 * megfelelő pontindex a tervezett útvonalon (összevetéshez).
 */
data class TrainedRoute(
    val id: String, val createdAt: Long, val destName: String, val dest: LatLng, val vehicle: String,
    val planned: List<LatLng>, val plannedTimeS: Double, val plannedLengthM: Double,
    val driven: List<LatLng>, val drivenLengthM: Double, val drivenDurationS: Double,
    val plannedFrom: Int, val plannedTo: Int,
)

/** Átmenő pont a tervezőnek (a menetirány a megfelelő pályára illesztéshez), és a csoport helye a megállók között. */
class ViaPoint(val at: LatLng, val heading: Double?)
class ViaGroup(val before: Int, val pts: List<ViaPoint>)

/** Mennyi az egyező szakasz (hol kezdődik az új terven, melyik betanítás). */
class TrainedMatch(val t: TrainedRoute, val along: Double)

const val MAX_TRAINED = 40

// ───────── Tárolás ─────────
fun trainedToJson(list: List<TrainedRoute>): String = JSONArray(list.map { t ->
    JSONObject().put("id", t.id).put("at", t.createdAt).put("dn", t.destName).put("dlat", t.dest.lat).put("dlng", t.dest.lng).put("veh", t.vehicle)
        .put("pl", encodePolyline(t.planned, 6)).put("pt", t.plannedTimeS).put("pm", t.plannedLengthM)
        .put("dr", encodePolyline(t.driven, 6)).put("dm", t.drivenLengthM).put("ds", t.drivenDurationS)
        .put("pf", t.plannedFrom).put("pe", t.plannedTo)
}).toString()

fun trainedFromJson(text: String): List<TrainedRoute> {
    val a = JSONArray(text); val out = ArrayList<TrainedRoute>()
    for (i in 0 until a.length()) runCatching {
        val o = a.getJSONObject(i)
        out.add(TrainedRoute(o.getString("id"), o.optLong("at"), o.optString("dn"), LatLng(o.getDouble("dlat"), o.getDouble("dlng")), o.optString("veh", "car"),
            decodePolyline(o.getString("pl"), 6), o.optDouble("pt", 0.0), o.optDouble("pm", 0.0),
            decodePolyline(o.getString("dr"), 6), o.optDouble("dm", 0.0), o.optDouble("ds", 0.0), o.optInt("pf"), o.optInt("pe")))
    }
    return out
}

// ───────── Mérések, mintavétel ─────────
fun pathLengthM(p: List<LatLng>): Double { var s = 0.0; for (i in 1 until p.size) s += distanceMeters(p[i - 1], p[i]); return s }

private fun headingAt(p: List<LatLng>, i: Int): Double? {
    if (p.size < 2) return null
    val from = p[i.coerceIn(0, p.size - 1)]
    for (j in i + 1 until p.size) if (distanceMeters(from, p[j]) >= 20.0) return bearingDegrees(from, p[j])
    for (j in i - 1 downTo 0) if (distanceMeters(from, p[j]) >= 20.0) return bearingDegrees(p[j], from)
    return null
}

/**
 * A betanított útból legfeljebb `maxN` átmenő pont, a megtett úton egyenletesen elosztva (az első és az utolsó mindig benne van);
 * mindegyikhez a haladási irány, hogy a tervező a megfelelő pályára (autópályán a haladási irányba eső oldalra) illessze.
 */
fun sampleVia(path: List<LatLng>, maxN: Int): List<ViaPoint> {
    if (path.size < 2 || maxN < 2) return emptyList()
    val cum = DoubleArray(path.size); for (i in 1 until path.size) cum[i] = cum[i - 1] + distanceMeters(path[i - 1], path[i])
    val total = cum.last(); if (total < 1.0) return emptyList()
    val n = min(maxN, max(2, (total / 1500.0).toInt() + 2))          // kb. 1,5 km-enként egy pont
    val idx = ArrayList<Int>()
    for (k in 0 until n) {
        val target = total * k / (n - 1)
        var i = 0; while (i < path.size - 1 && cum[i] < target) i++
        if (idx.isEmpty() || idx.last() != i) idx.add(i)
    }
    return idx.map { i -> ViaPoint(path[i], headingAt(path, i)?.let { ((it % 360) + 360) % 360 }) }
}

// ───────── Illesztés az új tervhez ─────────
const val TRAIN_DEST_M = 150.0     // az úticél ennyin belül egyezik
const val TRAIN_START_M = 80.0     // a betanított szakasz kezdete ennyin belül esik az új tervezett útra

/**
 * Azok a betanítások, amelyek az új tervhez illenek: ugyanaz az úticél és jármű, és a tervezett útvonal áthalad a betanított szakasz
 * kezdőpontján. Az útvonal menti sorrendben adja vissza.
 */
fun matchTrained(all: List<TrainedRoute>, plan: NavRoute, dest: LatLng, vehicle: String): List<TrainedMatch> =
    all.filter { it.vehicle == vehicle && it.driven.size >= 2 && distanceMeters(it.dest, dest) <= TRAIN_DEST_M }
        .mapNotNull { t -> val s = locateOnRoute(plan, t.driven.first(), null); if (s.off <= TRAIN_START_M) TrainedMatch(t, s.along) else null }
        .sortedBy { it.along }

// ───────── Másolható szövegek ─────────
private fun pts(p: List<LatLng>): String {
    val sb = StringBuilder("[")
    p.forEachIndexed { i, q -> if (i > 0) sb.append(','); sb.append(String.format(Locale.US, "[%.6f,%.6f]", q.lat, q.lng)) }
    return sb.append(']').toString()
}
private fun iso(t: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(java.util.Date(t))
private fun head(t: TrainedRoute) = "\"azonosito\":${JSONObject.quote(t.id)},\"letrehozva\":\"${iso(t.createdAt)}\",\"jarmu\":${JSONObject.quote(t.vehicle)}," +
    "\"uticel\":{\"nev\":${JSONObject.quote(t.destName)},\"lat\":${String.format(Locale.US, "%.6f", t.dest.lat)},\"lng\":${String.format(Locale.US, "%.6f", t.dest.lng)}}"

/** A teljes bejegyzés: úticél, az eredeti tervezett útvonal és a betanított útvonal (koordináták: [lat,lng]). */
fun trainedCopyFull(t: TrainedRoute): String =
    "{\"tipus\":\"OurPlace betanitott utvonal (teljes)\",${head(t)}," +
        "\"eredeti_tervezett_utvonal\":{\"hossz_m\":${t.plannedLengthM.toLong()},\"ido_s\":${t.plannedTimeS.toLong()},\"pontok\":${pts(t.planned)}}," +
        "\"betanitott_utvonal\":{\"hossz_m\":${t.drivenLengthM.toLong()},\"ido_s\":${t.drivenDurationS.toLong()},\"pontok\":${pts(t.driven)}}," +
        "\"betanitott_szakasz_a_tervezett_utvonalon\":{\"index_tol\":${t.plannedFrom},\"index_ig\":${t.plannedTo}}}"

/** Csak az útszakasz: a betanított szakasz pontjai és a tervezett útvonal megfelelő szakasza (összevetéshez), az úticéllal. */
fun trainedCopySegment(t: TrainedRoute): String {
    val a = min(t.plannedFrom, t.plannedTo).coerceIn(0, max(0, t.planned.size - 1)); val b = max(t.plannedFrom, t.plannedTo).coerceIn(0, max(0, t.planned.size - 1))
    val seg = if (t.planned.isEmpty()) emptyList() else t.planned.subList(a, b + 1)
    return "{\"tipus\":\"OurPlace betanitott utvonal (szakasz)\",${head(t)}," +
        "\"betanitott_szakasz\":{\"kezdopont\":${pts(listOf(t.driven.first()))},\"vegpont\":${pts(listOf(t.driven.last()))},\"hossz_m\":${t.drivenLengthM.toLong()},\"ido_s\":${t.drivenDurationS.toLong()},\"pontok\":${pts(t.driven)}}," +
        "\"tervezett_megfelelo_szakasz\":{\"pontok\":${pts(seg)}}}"
}
