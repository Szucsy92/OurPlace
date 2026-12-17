// ══════════════════════════════════════════════════════════════════════════════
// Journal.kt — Saját napló: hol voltál, mennyi ideig, mennyit utaztál (nap / hét / hónap / év)
//
// A tartózkodás-követő (Visits.kt) minden lezárt és mostani tartózkodását megőrzi, az utakat (hossz, közlekedési mód,
// érintett települések) a mérésekből méri, és jelzi, ha egy ideig nem volt mérés (kikapcsolt telefon). Ebből áll össze az
// idővonal: tartózkodás (otthon / más hely), úton, nincs adat. Ugyanazon a helyen (mentett hely, utca, település) egymás után
// töltött idő egy sor; ha közben máshol jártál, az újabb látogatás külön sor. Minden adat csak ezen a telefonon marad.
// Tiszta Kotlin, egységtesztelhető.
//
// Részei:
//   • Küszöbök
//   • JStay / JTrip / JGap / Journal – a tárolt adat
//   • Címke és csoportkulcs (mentett hely neve, utca + település, település)
//   • syncJournal – a tartózkodás-követő állapotának átvezetése
//   • TripAcc / tripStep / journalFix – a mostani út mérése (hossz, mód, érintett települések)
//   • Mentés / betöltés (JSON)
//   • Idővonal (journalRows) – összevont tartózkodások, utak, adathiány
//   • Időszakok – nap / hét / hónap / év és a bontásuk
//   • Összesítés – kategóriák, helyek, utazás
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

// ───────── Küszöbök ─────────
/** Ennél hosszabb mérés nélküli idő úton „nincs adat” (kikapcsolt megosztásnál félóránként jön mérés, ez a ráhagyással). */
const val JOURNAL_NODATA_MS = 70 * 60_000L
/** Ugyanazon a helyen két tartózkodás ennyi úton töltött idővel köztük egynek számít (pl. ugyanabban az utcában pár lépés). */
const val JOURNAL_MERGE_MS = 10 * 60_000L
/** Ennyi ideig őrizzük a naplót (három év: az éves nézet az előző éveket is mutatja). */
const val JOURNAL_KEEP_MS = 3L * 366 * 86_400_000L
/** Az otthon (kedvencek: Otthon) körül ennyin belül otthon vagy. */
const val HOME_NEAR_M = 150.0
/** Az út hosszába csak ekkora (de legalább a pontosságnyi) elmozdulás számít: álló helyzetben a GPS-szórás nem „utazás”. */
private const val TRIP_STEP_M = 15.0
/** Ennél ritkább mérések között a közlekedési mód ideje nem ismert (szünetelt a követés). */
private const val TRIP_MAX_DT_MS = 3 * 60_000L
/** Ennyi megtett út után nézzük meg, melyik településen jársz (az érintett települések listájához). */
private const val VIA_STEP_M = 1500.0
/** Ennél pontatlanabb pont az út méréséből kimarad. */
private const val TRIP_MAX_ACC_M = 100.0

// ───────── A tárolt adat ─────────
/**
 * Egy tartózkodás: mettől meddig (null = most is ott), hol, a mentett hely neve (ha az), hogy az érkezés / indulás becsült-e,
 * és a címkéhez az utca (a címek engedélyezése után, Nominatim; "" = nincs utcanév) és a település.
 */
data class JStay(val start: Long, val end: Long?, val lat: Double, val lng: Double, val placeId: String? = null, val name: String? = null,
                 val approxStart: Boolean = false, val approxEnd: Boolean = false, val road: String? = null, val town: String? = null)

/** Egy mért útszakasz: mettől meddig, megtett út (m), módonként eltöltött idő, érintett települések (sorrendben). */
data class JTrip(val start: Long, val end: Long, val distM: Double, val modes: Map<TransportMode, Long> = emptyMap(), val via: List<String> = emptyList())

/** Adathiány: ennyi ideig nem volt mérés (kikapcsolt telefon, vagy nem futott a mérés). */
data class JGap(val start: Long, val end: Long)

/** A napló: mióta rögzít, tartózkodások, utak, adathiányok, az utolsó mérés ideje és a most mért út (ha épp úton vagy). */
data class Journal(val startedAt: Long, val stays: List<JStay> = emptyList(), val trips: List<JTrip> = emptyList(), val gaps: List<JGap> = emptyList(),
                   val lastObs: Long = startedAt, val trip: TripAcc? = null)

// ───────── Címke és csoportkulcs ─────────
/** A hely neve a naplóban: mentett hely neve, különben utca és település, különben település. */
fun JStay.label(): String = name ?: road?.takeIf { it.isNotBlank() }?.let { r -> if (town != null && !r.contains(town)) "$r, $town" else r }
    ?: town ?: "Ismeretlen hely"

/** Csoportkulcs: ugyanaz a mentett hely, ugyanaz az utca (településsel), vagy ugyanaz a település; különben ~100 m-es rács. */
fun JStay.key(): String = name?.let { "n:" + it.lowercase(Locale.ROOT) }
    ?: road?.takeIf { it.isNotBlank() }?.let { "r:" + it.lowercase(Locale.ROOT) + "|" + (town ?: "") }
    ?: town?.let { "t:$it" } ?: String.format(Locale.US, "c:%.3f,%.3f", lat, lng)

/**
 * Otthon-e egy tartózkodás: a mentett helyek közül az „Otthon” nevű (vagy a kedvenc Otthon közelében lévő), illetve a kedvenc
 * Otthon [HOME_NEAR_M] körzete. Utólag beállított otthonra a régi bejegyzések is otthonnak számítanak.
 */
fun homeTester(places: List<Place>, homeFav: LatLng?): (JStay) -> Boolean {
    /** „Otthon” jellegű név. */
    fun homeName(n: String?) = n != null && n.trim().lowercase(Locale.ROOT).let { it.contains("otthon") || it == "itthon" || it == "home" || it == "ház" || it == "házunk" }
    val ids = places.filter { pl -> homeName(pl.name) || (homeFav != null && pl.spots.any { distanceMeters(LatLng(it.lat, it.lng), homeFav) <= HOME_NEAR_M }) }
        .map { it.id }.toSet()
    val names = places.filter { it.id in ids }.map { it.name }.toSet()
    return { s -> (s.placeId != null && s.placeId in ids) || (s.name != null && (s.name in names || homeName(s.name))) ||
        (homeFav != null && distanceMeters(LatLng(s.lat, s.lng), homeFav) <= HOME_NEAR_M) }
}

// ───────── A tartózkodás-követő átvezetése ─────────
/**
 * A követő friss állapotát beírja a naplóba: a mostani és az előző tartózkodást (a kezdés ideje azonosít), lezárja a már nem
 * aktuális nyitott bejegyzést, és adathiányt jegyez, ha [gapFrom] (az előző mérés ideje) óta túl sok idő telt el.
 * [townOf]: település a ponthoz (offline jegyzék). @return az új napló, és hogy érdemes-e menteni (szerkezeti változás).
 */
fun syncJournal(j: Journal, s: StayState, gapFrom: Long?, townOf: (LatLng) -> String?): Pair<Journal, Boolean> {
    var stays = j.stays; var gaps = j.gaps; var changed = false
    if (gapFrom != null && s.lastObs - gapFrom > JOURNAL_NODATA_MS && gaps.none { it.start == gapFrom }) { gaps = gaps + JGap(gapFrom, s.lastObs); changed = true }

    /** Beírás, vagy a meglévő bejegyzés frissítése (vége, név, becsült-e). */
    fun upsert(v: StayInfo, placeId: String?) {
        val i = stays.indexOfFirst { kotlin.math.abs(it.start - v.since) < 1000 }
        if (i < 0) {
            stays = (stays + JStay(v.since, v.left, v.lat, v.lng, placeId, v.name, v.approx, v.leftApprox, town = townOf(LatLng(v.lat, v.lng)))).sortedBy { it.start }
            changed = true
        } else {
            val o = stays[i]
            val n = o.copy(end = v.left, name = v.name ?: o.name, placeId = placeId ?: o.placeId, approxEnd = v.leftApprox)
            if (n != o) { stays = stays.toMutableList().also { it[i] = n }; changed = true }
        }
    }
    s.prev?.let { if (it.left != null) upsert(it, null) }
    val cur = s.current()
    if (cur != null) upsert(cur, s.placeId)
    // Nyitva maradt, de már nem a mostani: lezárjuk (a következő kezdetével, vagy az utolsó méréssel; becsült)
    val stale = stays.withIndex().filter { (_, st) -> st.end == null && (cur == null || kotlin.math.abs(st.start - cur.since) >= 1000) }
    if (stale.isNotEmpty()) {
        val l = stays.toMutableList()
        for ((i, st) in stale) l[i] = st.copy(end = maxOf(st.start, stays.getOrNull(i + 1)?.start ?: j.lastObs), approxEnd = true)
        stays = l; changed = true
    }
    val obs = maxOf(j.lastObs, s.lastObs)
    return j.copy(stays = stays, gaps = gaps, lastObs = obs, startedAt = minOf(j.startedAt, stays.firstOrNull()?.start ?: j.startedAt)) to changed
}

// ───────── A mostani út mérése ─────────
/**
 * Mérés alatt álló út: mióta, utolsó mérés ideje, az utolsó beszámított pont, megtett út, módonkénti idő, érintett települések,
 * az utolsó településnézés helye, és a mostani jelölt hely kezdete ([cand]) a módok / út akkori állásával: ha ott tartózkodás
 * lesz, az út az érkezéssel ér véget, és a jelölt időben (pl. a boltban sétálva) gyűjtött idő nem az úthoz tartozik.
 */
data class TripAcc(val start: Long, val lastT: Long, val countP: LatLng, val distM: Double, val modes: Map<TransportMode, Long> = emptyMap(),
                   val via: List<String> = emptyList(), val viaP: LatLng? = null,
                   val cand: Long = 0L, val candModes: Map<TransportMode, Long> = emptyMap(), val candDist: Double = 0.0)

/**
 * Egy mért pont úton: hosszabbítja az utat (csak a GPS-szórásnál nagyobb elmozdulás számít), a közlekedési mód idejét
 * (ismert módnál, sűrű méréskor), és felírja az érintett településeket. Az új út az előző tartózkodás elhagyásától indul
 * ([from]), ha az friss, és onnan mérjük a távolságot.
 */
fun tripStep(a: TripAcc?, p: LatLng, acc: Double?, mode: TransportMode?, t: Long, from: StayInfo?, townOf: (LatLng) -> String?,
             candSince: Long? = null): TripAcc? {
    if ((acc ?: 0.0) > TRIP_MAX_ACC_M) return a
    val x0 = a ?: run {
        val f = from?.takeIf { it.left != null && t - it.left in 0..JOURNAL_MERGE_MS }
        TripAcc(f?.left ?: t, t, if (f != null) LatLng(f.lat, f.lng) else p, 0.0)
    }
    val x = x0
    if (t <= x.lastT && a != null) return a
    val dt = t - x.lastT
    val modes = if (mode != null && dt in 1..TRIP_MAX_DT_MS) x.modes + (mode to ((x.modes[mode] ?: 0L) + minOf(dt, 60_000L))) else x.modes
    val d = distanceMeters(x.countP, p)
    val moved = d >= maxOf(TRIP_STEP_M, acc ?: 0.0)
    var via = x.via; var viaP = x.viaP
    if (viaP == null || distanceMeters(viaP, p) >= VIA_STEP_M) {
        viaP = p
        townOf(p)?.let { tn -> if (via.lastOrNull() != tn && via.size < 12) via = via + tn }
    }
    val y = x.copy(lastT = t, modes = modes, via = via, viaP = viaP, countP = if (moved) p else x.countP, distM = if (moved) x.distM + d else x.distM)
    // Új jelölt hely: az út állása az odaérkezéssel együtt megjegyezve (ha itt tartózkodás lesz, az út ezzel zárul)
    return if (candSince != null && candSince != y.cand) y.copy(cand = candSince, candModes = y.modes, candDist = y.distM) else y
}

/**
 * Egy mérés a naplóban (a tartózkodás átvezetése után): ha most tartózkodsz valahol, a mért út lezárul az érkezéssel; ha az
 * előző mérés óta túl sok idő telt el (lemerült / kikapcsolt telefon), a mért út ott lezárul, és új indul (a kimaradt idő nem
 * mosódik bele); úton a pont az utat hosszabbítja. [mode]: a közlekedési mód (null = ritka mérés, nem ismert).
 * @return az új napló, és hogy lezárult-e út (mentendő).
 */
fun journalFix(j: Journal, s: StayState?, p: LatLng, acc: Double?, mode: TransportMode?, t: Long, townOf: (LatLng) -> String?): Pair<Journal, Boolean> {
    val cur = s?.current()
    var tr = j.trip; var trips = j.trips; var closed = false
    if (tr != null && (cur != null || t - tr.lastT > JOURNAL_NODATA_MS)) {
        tr.finish(cur?.since ?: tr.lastT)?.let { trips = trips + it }
        tr = null; closed = true
    }
    if (cur == null) tr = tripStep(tr, p, acc, mode, t, s?.prev, townOf, s?.takeIf { !it.confirmed }?.since)
    return j.copy(trip = tr, trips = trips) to closed
}

/**
 * Az út lezárása az érkezéskor (legfeljebb az utolsó mérésig); ha az érkezés a jelölt hely kezdete, a módok és a hossz annak
 * idejéig számítanak. A perc alatti, mozgás nélküli út nem kerül be.
 */
fun TripAcc.finish(end: Long): JTrip? {
    val e = minOf(end, lastT).coerceAtLeast(start)
    val atCand = cand != 0L && kotlin.math.abs(end - cand) < 1000
    val m = if (atCand) candModes else modes; val d = if (atCand) candDist else distM
    return if (e - start >= 60_000L && (d >= 50.0 || m.isNotEmpty())) JTrip(start, e, d, m, via) else null
}

/** A régi bejegyzések elhagyása (megőrzési idő). */
fun Journal.pruned(now: Long): Journal {
    val cut = now - JOURNAL_KEEP_MS
    if (startedAt >= cut) return this
    return copy(startedAt = cut, stays = stays.filter { (it.end ?: now) >= cut }, trips = trips.filter { it.end >= cut }, gaps = gaps.filter { it.end >= cut })
}

// ───────── Mentés / betöltés ─────────
/** A napló JSON-ként (rövid kulcsokkal: egy év ~0,5 MB). */
fun Journal.toJson(): String {
    val o = JSONObject().put("v", 1).put("start", startedAt).put("obs", lastObs)
    val a = JSONArray()
    for (s in stays) {
        val x = JSONObject().put("s", s.start).put("la", s.lat).put("lo", s.lng)
        s.end?.let { x.put("e", it) }; s.placeId?.let { x.put("pid", it) }; s.name?.let { x.put("n", it) }
        if (s.approxStart) x.put("as", true); if (s.approxEnd) x.put("ae", true)
        s.road?.let { x.put("r", it) }; s.town?.let { x.put("t", it) }
        a.put(x)
    }
    o.put("stays", a)
    /** Módonkénti idő. */
    fun modes(m: Map<TransportMode, Long>) = JSONObject().also { x -> m.forEach { (k, v) -> x.put(k.wire, v) } }
    /** Településlista. */
    fun names(l: List<String>) = JSONArray().also { x -> l.forEach { x.put(it) } }
    o.put("trips", JSONArray().also { x -> trips.forEach { t -> x.put(JSONObject().put("s", t.start).put("e", t.end).put("d", t.distM).put("m", modes(t.modes)).put("via", names(t.via))) } })
    o.put("gaps", JSONArray().also { x -> gaps.forEach { g -> x.put(JSONObject().put("s", g.start).put("e", g.end)) } })
    trip?.let { t ->
        val x = JSONObject().put("s", t.start).put("l", t.lastT).put("la", t.countP.lat).put("lo", t.countP.lng).put("d", t.distM).put("m", modes(t.modes)).put("via", names(t.via))
        t.viaP?.let { x.put("vla", it.lat).put("vlo", it.lng) }
        if (t.cand != 0L) x.put("c", t.cand).put("cm", modes(t.candModes)).put("cd", t.candDist)
        o.put("trip", x)
    }
    return o.toString()
}

/** Napló a JSON-ból; hibás bejegyzés kimarad, hibás fájlnál null. */
fun parseJournal(text: String): Journal? = runCatching {
    val o = JSONObject(text)
    /** Módonkénti idő. */
    fun modes(x: JSONObject?): Map<TransportMode, Long> = x?.let { m -> TransportMode.values().mapNotNull { k -> if (m.has(k.wire)) k to m.getLong(k.wire) else null }.toMap() } ?: emptyMap()
    /** Településlista. */
    fun names(x: JSONArray?): List<String> = x?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    /** Elhagyható szövegmező. */
    fun str(x: JSONObject, k: String): String? = if (x.has(k)) x.getString(k) else null
    val sa = o.getJSONArray("stays")
    val stays = (0 until sa.length()).mapNotNull { i -> runCatching { val x = sa.getJSONObject(i)
        JStay(x.getLong("s"), if (x.has("e")) x.getLong("e") else null, x.getDouble("la"), x.getDouble("lo"), str(x, "pid"), str(x, "n"),
            x.optBoolean("as", false), x.optBoolean("ae", false), str(x, "r"), str(x, "t")) }.getOrNull() }.sortedBy { it.start }
    val ta = o.optJSONArray("trips") ?: JSONArray()
    val trips = (0 until ta.length()).mapNotNull { i -> runCatching { val x = ta.getJSONObject(i)
        JTrip(x.getLong("s"), x.getLong("e"), x.getDouble("d"), modes(x.optJSONObject("m")), names(x.optJSONArray("via"))) }.getOrNull() }
    val ga = o.optJSONArray("gaps") ?: JSONArray()
    val gaps = (0 until ga.length()).mapNotNull { i -> runCatching { val x = ga.getJSONObject(i); JGap(x.getLong("s"), x.getLong("e")) }.getOrNull() }
    val trip = o.optJSONObject("trip")?.let { x -> runCatching {
        TripAcc(x.getLong("s"), x.getLong("l"), LatLng(x.getDouble("la"), x.getDouble("lo")), x.getDouble("d"), modes(x.optJSONObject("m")), names(x.optJSONArray("via")),
            if (x.has("vla")) LatLng(x.getDouble("vla"), x.getDouble("vlo")) else null,
            if (x.has("c")) x.getLong("c") else 0L, modes(x.optJSONObject("cm")), if (x.has("cd")) x.getDouble("cd") else 0.0) }.getOrNull() }
    val start = o.getLong("start")
    Journal(start, stays, trips, gaps, if (o.has("obs")) o.getLong("obs") else start, trip)
}.getOrNull()

// ───────── Idővonal ─────────
/** Mire ment el az idő: otthon, más helyen, úton, vagy nincs róla adat. */
enum class JKind { HOME, PLACE, TRAVEL, NODATA }

/**
 * Egy összevont tartózkodás: csoportkulcs, címke, otthon-e, mettől meddig (a teljes, nem levágott idő), most is ott vagy-e,
 * becsült-e a kezdés / vég, hol (középpont, település), és hány tartózkodásból állt össze.
 */
data class JStayRow(val key: String, val label: String, val home: Boolean, val start: Long, val end: Long, val open: Boolean,
                    val approxStart: Boolean, val approxEnd: Boolean, val lat: Double, val lng: Double, val town: String? = null, val parts: Int = 1)

/** Egy idővonal-sor: fajta, mettől meddig; tartózkodásnál a hely, úton az, ahonnan és ahova (ha ismert). */
data class JRow(val kind: JKind, val start: Long, val end: Long, val stay: JStayRow? = null, val from: JStayRow? = null, val to: JStayRow? = null)

/**
 * A napló idővonala a kezdetétől most-ig: tartózkodások (az egymás után ugyanazon a helyen töltöttek összevonva), közöttük az
 * utak, az adathiányok kivágva az utakból (tartózkodás közben nem: ott voltál). Ha most nem tartózkodsz sehol és régóta
 * nincs mérés, a vége „nincs adat”. [isHome]: otthon-e egy tartózkodás (homeTester).
 */
fun journalRows(j: Journal, isHome: (JStay) -> Boolean, now: Long): List<JRow> {
    val sorted = j.stays.filter { it.start < now }.sortedBy { it.start }
    // Tartózkodás-sorok: a vég a következő kezdeténél nem lehet később; ugyanazon a helyen rövid út után összevonva
    val stays = ArrayList<JStayRow>()
    for ((i, s) in sorted.withIndex()) {
        val next = sorted.getOrNull(i + 1)?.start ?: Long.MAX_VALUE
        val end = minOf(s.end ?: now, next, now)
        if (end <= s.start) continue
        val row = JStayRow(s.key(), s.label(), isHome(s), s.start, end, s.end == null, s.approxStart, s.approxEnd, s.lat, s.lng, s.town)
        val last = stays.lastOrNull()
        if (last != null && last.key == row.key && row.start - last.end <= JOURNAL_MERGE_MS)
            stays[stays.size - 1] = last.copy(end = row.end, open = row.open, approxEnd = row.approxEnd, parts = last.parts + row.parts)
        else stays.add(row)
    }
    val raw = ArrayList<JRow>()
    var t = minOf(j.startedAt, stays.firstOrNull()?.start ?: j.startedAt)
    var prev: JStayRow? = null
    for (s in stays) {
        if (s.start > t) raw.add(JRow(JKind.TRAVEL, t, s.start, from = prev, to = s))
        raw.add(JRow(if (s.home) JKind.HOME else JKind.PLACE, s.start, s.end, stay = s))
        t = s.end; prev = s
    }
    if (prev?.open != true && now > t) raw.add(JRow(JKind.TRAVEL, t, now, from = prev))
    // Adathiány: a mentett hiányok és a végén a régóta tartó mérésszünet (csak úton)
    val gaps = j.gaps.toMutableList()
    if (prev?.open != true && now - j.lastObs > JOURNAL_NODATA_MS) gaps.add(JGap(maxOf(j.lastObs, t), now))
    val out = ArrayList<JRow>()
    for (r in raw) {
        if (r.kind != JKind.TRAVEL) { out.add(r); continue }
        var from = r.start
        for (g in gaps.filter { it.end > r.start && it.start < r.end }.sortedBy { it.start }) {
            val gs = maxOf(g.start, r.start); val ge = minOf(g.end, r.end)
            if (gs > from) out.add(r.copy(start = from, end = gs))
            if (ge > gs) out.add(JRow(JKind.NODATA, gs, ge))
            from = maxOf(from, ge)
        }
        if (r.end > from) out.add(r.copy(start = from))
    }
    return out
}

// ───────── Időszakok ─────────
/** Az időszak szintje (a diagram bontása): nap → órák, hét → napok, hónap → hetek, év → hónapok. */
enum class JLevel { DAY, WEEK, MONTH, YEAR }

/**
 * Egy időszak: szint, első napja, és a [from, to) időköz (ezredmásodperc). A hónap hetei a hónapra vágva (pl. dec. 28–31.);
 * ilyenkor [clipped] igaz, és a lefúrás a teljes hetet mutatja.
 */
data class JPeriod(val level: JLevel, val first: LocalDate, val last: LocalDate, val from: Long, val to: Long, val clipped: Boolean = false)

/** Egy nap kezdete (helyi idő szerint, ezredmásodperc). */
private fun LocalDate.startMs(zone: ZoneId): Long = atStartOfDay(zone).toInstant().toEpochMilli()

/** Az időszak, amelybe a nap esik ([level] szinten); a hét hétfőn kezdődik. */
fun periodOf(level: JLevel, d: LocalDate, zone: ZoneId): JPeriod {
    val first = when (level) {
        JLevel.DAY -> d
        JLevel.WEEK -> d.minusDays((d.dayOfWeek.value - DayOfWeek.MONDAY.value).toLong())
        JLevel.MONTH -> d.withDayOfMonth(1)
        JLevel.YEAR -> d.withDayOfYear(1)
    }
    val next = when (level) { JLevel.DAY -> first.plusDays(1); JLevel.WEEK -> first.plusWeeks(1); JLevel.MONTH -> first.plusMonths(1); JLevel.YEAR -> first.plusYears(1) }
    return JPeriod(level, first, next.minusDays(1), first.startMs(zone), next.startMs(zone))
}

/** A szomszédos időszak ([n] = -1 előző, +1 következő). */
fun JPeriod.shift(n: Int, zone: ZoneId): JPeriod = periodOf(level, when (level) {
    JLevel.DAY -> first.plusDays(n.toLong()); JLevel.WEEK -> first.plusWeeks(n.toLong()); JLevel.MONTH -> first.plusMonths(n.toLong()); JLevel.YEAR -> first.plusYears(n.toLong())
}, zone)

/** Az időszak bontása a diagram oszlopaihoz: év → 12 hónap, hónap → hetek (a hónapra vágva), hét → 7 nap; nap → üres. */
fun JPeriod.children(zone: ZoneId): List<JPeriod> = when (level) {
    JLevel.YEAR -> (0 until 12).map { periodOf(JLevel.MONTH, first.plusMonths(it.toLong()), zone) }
    JLevel.WEEK -> (0 until 7).map { periodOf(JLevel.DAY, first.plusDays(it.toLong()), zone) }
    JLevel.DAY -> emptyList()
    JLevel.MONTH -> {
        val out = ArrayList<JPeriod>(); var d = first
        while (!d.isAfter(last)) {
            val w = periodOf(JLevel.WEEK, d, zone)
            val a = if (w.first.isBefore(first)) first else w.first; val b = if (w.last.isAfter(last)) last else w.last
            out.add(JPeriod(JLevel.WEEK, a, b, a.startMs(zone), b.plusDays(1).startMs(zone), clipped = a != w.first || b != w.last))
            d = b.plusDays(1)
        }
        out
    }
}

/** Egy pillanat napja helyi idő szerint. */
fun dayOf(t: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(t).atZone(zone).toLocalDate()

// ───────── Összesítés ─────────
/** Az időszak megoszlása (ezredmásodperc): otthon, más helyeken, úton, nincs adat; a maradék (a napló előtt / a jövő) nincs benne. */
data class JTotals(val home: Long = 0, val place: Long = 0, val travel: Long = 0, val nodata: Long = 0) {
    /** Mindösszesen (a napló idején belül). */
    val total get() = home + place + travel + nodata
}

/** Két időköz átfedése (ezredmásodperc). */
private fun overlap(a0: Long, a1: Long, b0: Long, b1: Long) = maxOf(0L, minOf(a1, b1) - maxOf(a0, b0))

/** A sorok megoszlása a [from, to) időközben. */
fun journalTotals(rows: List<JRow>, from: Long, to: Long): JTotals {
    var h = 0L; var p = 0L; var tr = 0L; var n = 0L
    for (r in rows) {
        val o = overlap(r.start, r.end, from, to); if (o == 0L) continue
        when (r.kind) { JKind.HOME -> h += o; JKind.PLACE -> p += o; JKind.TRAVEL -> tr += o; JKind.NODATA -> n += o }
    }
    return JTotals(h, p, tr, n)
}

/** Egy hely az időszakban: kulcs, címke, otthon-e, ott töltött idő, hányszor (külön látogatás), utoljára mikor. */
data class JPlaceSum(val key: String, val label: String, val home: Boolean, val ms: Long, val visits: Int, val last: Long)

/** Helyenként összegezve (a leghosszabb elöl): ugyanaz a hely egy sor, a látogatások száma mellette. */
fun journalPlaces(rows: List<JRow>, from: Long, to: Long): List<JPlaceSum> =
    rows.filter { it.stay != null && overlap(it.start, it.end, from, to) > 0 }.groupBy { it.stay!!.key }.map { (k, l) ->
        val s = l.last().stay!!
        JPlaceSum(k, s.label, s.home, l.sumOf { overlap(it.start, it.end, from, to) }, l.size, l.maxOf { minOf(it.end, to) })
    }.sortedByDescending { it.ms }

/**
 * Utazás az időszakban: idő, megtett út (a mért utakból, időarányosan; ahol nem mértünk, légvonalban – ekkor [estimated]),
 * módonkénti idő, és az érintett települések (gyakoriság szerint).
 */
data class JTravelSum(val ms: Long, val distM: Double, val estimated: Boolean, val modes: Map<TransportMode, Long>, val via: List<String>)

/** Az utak összesítése a [from, to) időközben (lásd [JTravelSum]). */
fun journalTravel(rows: List<JRow>, trips: List<JTrip>, from: Long, to: Long): JTravelSum {
    var ms = 0L; var dist = 0.0; var est = false
    val modes = HashMap<TransportMode, Long>(); val via = LinkedHashMap<String, Int>()
    for (r in rows) {
        if (r.kind != JKind.TRAVEL) continue
        val o = overlap(r.start, r.end, from, to); if (o == 0L) continue
        ms += o
        val a = maxOf(r.start, from); val b = minOf(r.end, to)
        val ts = trips.filter { overlap(it.start, it.end, a, b) > 0 }
        val covered = ts.sumOf { overlap(it.start, it.end, a, b) }
        for (t in ts) {
            val f = overlap(t.start, t.end, a, b).toDouble() / maxOf(1L, t.end - t.start)
            dist += t.distM * f
            val sum = t.modes.values.sum().coerceAtLeast(1L)
            val k = minOf(1.0, (t.end - t.start).toDouble() / sum) * f
            t.modes.forEach { (m, v) -> modes[m] = (modes[m] ?: 0L) + (v * k).toLong() }
            t.via.forEach { via[it] = (via[it] ?: 0) + 1 }
        }
        // Részben vagy egyáltalán nem mért út (kikapcsolt megosztás): legalább a két tartózkodás légvonalbeli távolsága, időarányosan
        if (covered < (b - a) * 9 / 10 && r.from != null && r.to != null) {
            val measured = ts.sumOf { it.distM * overlap(it.start, it.end, a, b).toDouble() / maxOf(1L, it.end - it.start) }
            val line = distanceMeters(LatLng(r.from.lat, r.from.lng), LatLng(r.to.lat, r.to.lng)) * (b - a).toDouble() / maxOf(1L, r.end - r.start)
            if (line > 50 && line > measured) { dist += line - measured; est = true }
        }
    }
    return JTravelSum(ms, dist, est, modes, via.entries.sortedByDescending { it.value }.map { it.key })
}

/** Egy út-sor adatai a napi listához: megtett út (mért vagy légvonalban), módok, érintett települések (a két végpont nélkül). */
fun journalTripOf(r: JRow, trips: List<JTrip>): JTravelSum {
    val s = journalTravel(listOf(r), trips, r.start, r.end)
    val skip = setOfNotNull(r.from?.town, r.to?.town)
    return s.copy(via = s.via.filter { it !in skip })
}
