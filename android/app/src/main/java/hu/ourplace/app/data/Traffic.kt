// ══════════════════════════════════════════════════════════════════════════════
// Traffic.kt — Forgalmi adatok letöltése (TomTom, tartaléknak Útinform)
//
// Elsődleges forrás a TomTom Traffic Incidents API (élő dugók, balesetek, lezárások; kulccsal, napi 2 500 ingyenes
// kérés). Ha nincs kulcs, vagy a keret elfogyott / a kulcs hibás (HTTP 401/403/429), a tartalék az Útinform (Magyar
// Közút, Nemzeti Adathozzáférési Pont) DATEX II eseménylistája – ehhez a NAP-portálon kapott letöltési cím kell.
// Az útvonal mentén legfeljebb 50 km-es téglalapokban kérdezünk (a TomTom egy kérésben legfeljebb 10 000 km²-t enged).
// A helyzetünk csak téglalapként megy a TomTomhoz (azonosító nélkül); az Útinform-lista az egész országé.
//
// Részei:
//   • TrafficConfig, TrafficResult, TrafficQuota – beállítás, eredmény, keret-hiba
//   • routeBoxes – az útvonal (szakasza) téglalapokra bontva
//   • fetchTraffic – forrásválasztás (TomTom → Útinform)
//   • TomTom-kérés és -feldolgozás
//   • Útinform (DATEX II) letöltés és feldolgozás
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.LatLng
import hu.ourplace.app.domain.NavRoute
import hu.ourplace.app.domain.TKind
import hu.ourplace.app.domain.TrafficEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

// ───────── Beállítás, eredmény ─────────
/** A forgalmi források beállítása: TomTom-kulcs, és a tartalék Útinform (NAP) letöltési címe, felhasználó, jelszó. */
data class TrafficConfig(val tomtomKey: String, val napUrl: String = "", val napUser: String = "", val napPass: String = "")

/** Egy lekérdezés eredménye: az események, a forrás neve, és megjegyzés (pl. „TomTom-keret elfogyott”). */
data class TrafficResult(val events: List<TrafficEvent>, val source: String, val note: String? = null)

/** A TomTom elutasította a kérést (napi keret elfogyott, vagy a kulcs érvénytelen). */
class TrafficQuota(msg: String) : java.io.IOException(msg)

/** Keret-hiba után ennyi ideig nem kérdezzük a TomTomot (addig az Útinform felel). */
private const val QUOTA_PAUSE_MS = 60 * 60_000L
/** Az Útinform országos listája ennyi ideig érvényes (nem töltjük le újra). */
private const val DATEX_TTL_MS = 5 * 60_000L

// ───────── Téglalapok az útvonal mentén ─────────
/**
 * Az útvonal [from]–[to] szakasza (az elejétől mért méterben) legfeljebb [chunkM] hosszú darabokra bontva, darabonként
 * egy befoglaló téglalap (dél, nyugat, észak, kelet), kis ráhagyással. 50 km-es darab legfeljebb kb. 2 500 km².
 */
fun routeBoxes(r: NavRoute, from: Double = 0.0, to: Double = Double.MAX_VALUE, chunkM: Double = 50_000.0, padDeg: Double = .004): List<DoubleArray> {
    val out = ArrayList<DoubleArray>()
    var box: DoubleArray? = null; var start = 0.0
    for (i in r.points.indices) {
        val c = r.cum[i]
        if (c < from) continue
        if (c > to) break
        val p = r.points[i]
        val b = box
        if (b == null) { box = doubleArrayOf(p.lat, p.lng, p.lat, p.lng); start = c; continue }
        b[0] = minOf(b[0], p.lat); b[1] = minOf(b[1], p.lng); b[2] = maxOf(b[2], p.lat); b[3] = maxOf(b[3], p.lng)
        if (c - start >= chunkM) { out.add(b); box = doubleArrayOf(p.lat, p.lng, p.lat, p.lng); start = c }
    }
    box?.let { out.add(it) }
    return out.map { doubleArrayOf(it[0] - padDeg, it[1] - padDeg, it[2] + padDeg, it[3] + padDeg) }
}

/** Benne van-e a pont valamelyik téglalapban. */
private fun inBoxes(p: LatLng, boxes: List<DoubleArray>) = boxes.any { p.lat in it[0]..it[2] && p.lng in it[1]..it[3] }

// ───────── Forrásválasztás ─────────
/** Mikortól kérdezhetjük újra a TomTomot (keret-hiba után); 0 = most is. */
@Volatile private var tomtomPausedUntil = 0L

/**
 * Forgalmi események a téglalapokban. Elsőként a TomTom (ha van kulcs, és nincs szünetelve); ha az nem felel
 * (keret, kulcs, hálózat), az Útinform (ha be van állítva). Ha egyik sem ad választ, kivételt dob (a megjegyzéssel).
 */
suspend fun fetchTraffic(cfg: TrafficConfig, boxes: List<DoubleArray>): TrafficResult = withContext(Dispatchers.IO) {
    if (boxes.isEmpty()) return@withContext TrafficResult(emptyList(), "")
    val now = System.currentTimeMillis()
    var note: String? = null
    when {
        cfg.tomtomKey.isBlank() -> note = "nincs TomTom-kulcs"
        now < tomtomPausedUntil -> note = "TomTom-keret elfogyott"
        else -> try {
            return@withContext TrafficResult(boxes.flatMap { tomtom(cfg.tomtomKey, it) }.distinctBy { it.id }, "TomTom")
        } catch (q: TrafficQuota) {
            tomtomPausedUntil = now + QUOTA_PAUSE_MS; note = q.message
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            note = "TomTom nem elérhető"
        }
    }
    if (cfg.napUrl.isNotBlank()) return@withContext TrafficResult(datex(cfg).filter { e -> e.points.any { inBoxes(it, boxes) } }, "Útinform", note)
    throw java.io.IOException(note ?: "Nincs forgalmi forrás")
}

// ───────── TomTom ─────────
/** A TomTom válaszából kért mezők (csak ami kell: kisebb válasz). */
private const val TT_FIELDS = "{incidents{type,geometry{type,coordinates},properties{id,iconCategory,magnitudeOfDelay,length,delay,roadNumbers}}}"

/** Egy téglalap eseményei a TomTomtól. HTTP 401/403/429 → [TrafficQuota]. */
private fun tomtom(key: String, b: DoubleArray): List<TrafficEvent> {
    val bbox = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", b[1], b[0], b[3], b[2])
    val url = "https://api.tomtom.com/traffic/services/5/incidentDetails?key=${enc(key)}&bbox=$bbox&fields=${enc(TT_FIELDS)}" +
        "&language=hu-HU&timeValidityFilter=present"
    val c = URL(url).openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 8000; c.readTimeout = 15_000
    try {
        when (c.responseCode) {
            200 -> {}
            401, 403 -> throw TrafficQuota("TomTom-kulcs hibás")
            429 -> throw TrafficQuota("TomTom-keret elfogyott")
            else -> throw java.io.IOException("TomTom HTTP ${c.responseCode}")
        }
        return parseTomTom(JSONObject(c.inputStream.bufferedReader().use { it.readText() }))
    } finally { c.disconnect() }
}

/** URL-kódolás. */
private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

/** A TomTom ikon-kategória → eseményfajta. */
private fun tomtomKind(icon: Int) = when (icon) {
    1 -> TKind.ACCIDENT; 2 -> TKind.FOG; 3 -> TKind.DANGER; 4 -> TKind.RAIN; 5 -> TKind.ICE; 6 -> TKind.JAM
    7 -> TKind.LANE_CLOSED; 8 -> TKind.ROAD_CLOSED; 9 -> TKind.WORKS; 10 -> TKind.WIND; 11 -> TKind.FLOOD; 14 -> TKind.BROKEN
    else -> TKind.OTHER
}

/** A TomTom válasz (GeoJSON-szerű) feldolgozása. A kis, késés nélküli lassulásokat kihagyjuk (zaj). */
fun parseTomTom(root: JSONObject): List<TrafficEvent> {
    val arr = root.optJSONArray("incidents") ?: return emptyList()
    val out = ArrayList<TrafficEvent>()
    for (i in 0 until arr.length()) {
        val f = arr.optJSONObject(i) ?: continue
        val pr = f.optJSONObject("properties") ?: continue
        val g = f.optJSONObject("geometry") ?: continue
        val kind = tomtomKind(pr.optInt("iconCategory", 0))
        val delay = if (pr.isNull("delay")) 0 else pr.optInt("delay", 0)
        if (kind == TKind.JAM && delay < 60 && pr.optInt("magnitudeOfDelay", 0) <= 1) continue
        val coords = g.optJSONArray("coordinates") ?: continue
        val pts = if (g.optString("type") == "Point") listOfNotNull(lonLat(coords))
                  else (0 until coords.length()).mapNotNull { coords.optJSONArray(it)?.let(::lonLat) }
        if (pts.isEmpty()) continue
        val road = pr.optJSONArray("roadNumbers")?.let { a -> (0 until a.length()).map { a.optString(it) }.firstOrNull { it.isNotBlank() } }
        out.add(TrafficEvent(pr.optString("id").ifBlank { "tt$i" }, kind, pts, delay, if (pr.isNull("length")) 0 else pr.optDouble("length", 0.0).toInt(), road, "TomTom"))
    }
    return out
}

/** [hossz, szél] tömb → pont. */
private fun lonLat(a: JSONArray): LatLng? = if (a.length() >= 2) LatLng(a.optDouble(1), a.optDouble(0)) else null

// ───────── Útinform (DATEX II) ─────────
/** Az utolsó letöltés ideje és eseményei (az országos lista; DATEX_TTL_MS-ig újrahasznosítjuk). */
@Volatile private var datexCache: Pair<Long, List<TrafficEvent>>? = null

/** Az Útinform (NAP) DATEX II eseménylistája, gyorsítótárazva. Felhasználó/jelszó esetén alapszintű hitelesítéssel. */
private fun datex(cfg: TrafficConfig): List<TrafficEvent> {
    datexCache?.let { (at, list) -> if (System.currentTimeMillis() - at < DATEX_TTL_MS) return list }
    val c = URL(cfg.napUrl).openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", USER_AGENT); c.setRequestProperty("Accept", "application/xml")
    if (cfg.napUser.isNotBlank()) c.setRequestProperty("Authorization", "Basic " +
        android.util.Base64.encodeToString("${cfg.napUser}:${cfg.napPass}".toByteArray(), android.util.Base64.NO_WRAP))
    c.connectTimeout = 10_000; c.readTimeout = 40_000
    try {
        if (c.responseCode != 200) throw java.io.IOException("Útinform HTTP ${c.responseCode}")
        val list = c.inputStream.use { parseDatex(it) }
        datexCache = System.currentTimeMillis() to list
        return list
    } finally { c.disconnect() }
}

/**
 * DATEX II (v2.3) SituationPublication feldolgozása: rekordonként a típus (xsi:type), a koordináták (a „from” pontok
 * elöl, a „to” pontok hátul, így a sorrend a haladási irány), az útszám, és a típus-részletek (pl. roadClosed).
 * A felfüggesztett (suspended) rekordok kimaradnak.
 */
fun parseDatex(input: java.io.InputStream): List<TrafficEvent> {
    val xp = android.util.Xml.newPullParser()
    xp.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    xp.setInput(input, null)
    val out = ArrayList<TrafficEvent>()
    val stack = ArrayList<String>()
    var id = ""; var type = ""; var road: String? = null; var details = StringBuilder(); var suspended = false
    var startAt: Long? = null; var endAt: Long? = null
    val now = System.currentTimeMillis()
    val from = ArrayList<LatLng>(); val mid = ArrayList<LatLng>(); val to = ArrayList<LatLng>()
    var lat: Double? = null
    var inRec = false
    while (true) {
        when (xp.next()) {
            org.xmlpull.v1.XmlPullParser.END_DOCUMENT -> return out
            org.xmlpull.v1.XmlPullParser.START_TAG -> {
                val n = xp.name.substringAfter(':')
                if (n == "situationRecord") {
                    inRec = true; id = xp.getAttributeValue(null, "id") ?: "r${out.size}"
                    type = (xp.getAttributeValue(null, "xsi:type") ?: "").substringAfter(':')
                    road = null; details = StringBuilder(); suspended = false; from.clear(); mid.clear(); to.clear(); lat = null; startAt = null; endAt = null
                }
                stack.add(n)
            }
            org.xmlpull.v1.XmlPullParser.TEXT -> if (inRec && stack.isNotEmpty()) {
                val t = xp.text.trim(); val n = stack.last()
                if (t.isNotEmpty()) when {
                    n == "latitude" -> lat = t.toDoubleOrNull()
                    n == "longitude" -> { val la = lat; val lo = t.toDoubleOrNull()
                        if (la != null && lo != null && "locationForDisplay" !in stack) {
                            val p = LatLng(la, lo)
                            // A szakasz eleje / vége (Útinform: startPointOfLinearElement / endPointOfLinearElement; TPEG: from / to)
                            when {
                                "startPointOfLinearElement" in stack || "from" in stack || "fromPoint" in stack -> from.add(p)
                                "endPointOfLinearElement" in stack || "to" in stack || "toPoint" in stack -> to.add(p)
                                else -> mid.add(p)
                            }
                        }
                        lat = null }
                    n == "roadNumber" -> if (road == null) road = t
                    n == "validityStatus" -> if (t == "suspended") suspended = true
                    n == "overallStartTime" -> startAt = isoMs(t)
                    n == "overallEndTime" -> endAt = isoMs(t)
                    n.endsWith("Type") -> details.append(t).append(' ')
                }
            }
            org.xmlpull.v1.XmlPullParser.END_TAG -> {
                val n = stack.removeLastOrNull()
                if (n == "situationRecord") {
                    inRec = false
                    val pts = from + mid + to
                    // Csak a most érvényes (legfeljebb 10 percen belül kezdődő, még le nem járt) események
                    val live = (startAt == null || startAt!! <= now + 10 * 60_000L) && (endAt == null || endAt!! > now)
                    if (!suspended && live && pts.isNotEmpty()) out.add(TrafficEvent(id, datexKind(type, details.toString()), pts, 0, 0, road, "Útinform"))
                }
            }
        }
    }
}

/** ISO-időpont (pl. 2026-12-18T16:15:00+01:00) → ezredmásodperc; null, ha nem értelmezhető. */
private fun isoMs(t: String): Long? = runCatching { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()

/** DATEX II rekordtípus (és a részletek) → eseményfajta. */
fun datexKind(type: String, details: String): TKind {
    val t = type.lowercase(); val d = details.lowercase()
    return when {
        "accident" in t -> TKind.ACCIDENT
        "abnormaltraffic" in t -> TKind.JAM
        "maintenanceworks" in t || "constructionworks" in t || "roadworks" in t -> TKind.WORKS
        "roadorcarriagewayorlanemanagement" in t -> if ("roadclosed" in d || "carriagewayclosures" in d) TKind.ROAD_CLOSED else TKind.LANE_CLOSED
        "vehicleobstruction" in t -> TKind.BROKEN
        "environment" in t || "weather" in t -> when {
            "fog" in d -> TKind.FOG; "ice" in d || "snow" in d || "slippery" in d || "frost" in d -> TKind.ICE
            "wind" in d -> TKind.WIND; "rain" in d -> TKind.RAIN; "flood" in d -> TKind.FLOOD; else -> TKind.DANGER
        }
        "obstruction" in t || "conditions" in t || "animal" in t -> TKind.DANGER
        else -> TKind.OTHER
    }
}
