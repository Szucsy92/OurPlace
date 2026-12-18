// ══════════════════════════════════════════════════════════════════════════════
// DriftFilter.kt — Drift-szűrő (a saját pont simítása)
//
// A nyers GPS-fixekből a megjelenített pont: állva egy horgonyhoz rögzít (nem csúszkál), mozgásban Kalman-
// szűrővel követ. Kilépés csak bizonyítékkal (Doppler, lépés, tartós elmozdulás).
//
// Részei:
//   • RawFix / FilteredFix – be- és kimenet
//   • Hangolási állandók (pontosság, indítás, holtzóna, áthelyezés)
//   • Belső adattípusok
//   • DriftFilter: állapot, Kalman-segédek, klaszterezés
//   • filter(): 1) pontosság-hierarchia, 2) indítás, 3) állás és kilépés, 4) mozgás
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import java.util.Locale
import kotlin.math.*

// ───────── Be- és kimenet ─────────
/**
 * Drift-szűrő („horgony + bizonyíték” állapotgép); az iOS `DriftFilter.swift` ugyanezt valósítja meg.
 * ÁLLÁS: pontossággal súlyozott horgony; kilépés csak bizonyítékkal (Doppler, járás-jelzés, tartós elmozdulás).
 * MOZGÁS: állandó sebesség modellű Kalman-szűrő, Doppler-sebességgel javítva.
 */
data class RawFix(
    val lat: Double, val lng: Double, val acc: Double? = null, val speed: Double? = null,
    val speedAcc: Double? = null, val bearing: Double? = null, val at: Long? = null,
    val src: String? = null,            // "gps" | "network"
    val stepping: Boolean? = null,
    /** Lépések száma az utóbbi [STEP_BUDGET_MS]-ban (lépésérzékelővel); null = nincs lépésérzékelő. Gyalog ennél többet nem lehet haladni. */
    val steps: Int? = null,
    /** A gyorsulásmérő szerint a telefon fizikailag mozdulatlan (asztalon, helyben): ilyenkor a GPS-elmozdulás nem lehet valódi. */
    val physStill: Boolean? = null,
    /** Autóban ül (a közlekedési mód autó, még nem állt vissza gyalogosra): megállva szorosan rögzít, induláskor azonnal enged. */
    val vehicle: Boolean? = null,
)

/** A szűrő kimenete: megjelenítendő pont, sebesség, irány, mód, megjegyzés. */
data class FilteredFix(
    val lat: Double, val lng: Double, val acc: Double?, val speed: Double?, val bearing: Double?, val at: Long,
    val src: String?, val stepping: Boolean?,
    val mode: String,                   // "still" | "moving"
    val stoppedSince: Long?, val note: String?, val anchor: LatLng?, val distrust: Boolean, val dropped: Boolean = false,
)

// ───────── Hangolási állandók ─────────
private const val SAT_ACC = 20.0
private const val ROUGH_ACC = 30.0
private const val SAT_FRESH_MS = 22000L
// Hosszú szünet (pl. háttérből visszatérés) után a durva (hálózati / pontatlan) fix nem indíthatja újra a követést: a műholdas fixre várunk;
// ha ennyi ideig csak durva fix jön (pl. beltér), akkor elfogadjuk.
private const val ROUGH_RESEED_MS = 25000L
private const val INIT_ROUGH_MS = 8000L
private const val ACC_FLOOR = 6.0
private const val ACC_TRUST = 1.3
private const val STILL_SPEED = 0.5
private const val GO_SPEED = 0.55
private const val FAST_SPEED = 2.5
private const val STEP_MOVE_MIN_M = 2.0
private const val STEP_MOVE_ACC_K = 0.4
/** Lépésszámlálási ablak (SharingEngine) és a lépéshossz felső korlátja: ennél messzebbre lépések nélkül nem lehet elgyalogolni. */
const val STEP_BUDGET_MS = 180_000L
private const val STEP_LEN_MAX = 1.1
/** Testmozgás-bizonyíték (járás-jelzés / hiteles Doppler-séta) másodpercenként legfeljebb ennyi métert ér (futás ≈ 3, gyors séta ≈ 1,8). */
private const val WALK_MPS_MAX = 2.0
/** Ennél nagyobb elmozdulás már nem magyarázható beltéri sodródással (autó, hosszú út): bizonyíték nélkül is elfogadjuk. */
private const val FREE_JUMP_M = 150.0
/** Ha a bizonyíték nélküli távoli klaszter ennyi ideig (ms) egyezik, mégis elfogadjuk – de ideiglenes horgonyként (gyorsan visszajavítható). */
private const val ESCAPE_MS = 360_000L
/** Visszatérési pont: legalább ennyi ideig tartó (bevált) állás horgonya, ahová a bizonyíték nélküli „elcsúszás” után visszatér. */
private const val TETHER_MIN_STILL_MS = 180_000L
private const val TETHER_MAX_MS = 600_000L
private const val GO_FIXES = 2
private const val ENTER_MS = 5000L
private const val ENTER_FIXES = 4
private const val NO_SPEED_ENTER_MS = 20000L
private const val FAR_M = 30.0
private const val FAR_AGREE_M = 25.0
private const val FAR_STILL_MS = 45000L
private const val WALK_EXIT_METERS = 8.0
/** Holtzóna az állásból való kilépéshez (járás-jelzés / séta-sebesség / egyirányú elmozdulás): a horgonytól legalább ennyire kell lennie a pozíciónak.
 *  Rossz GPS-jelnél (nagy `acc`) a zóna nő, de legfeljebb [DEADZONE_MAX_M]. Gyors Doppler (autó, bicikli) nem várja meg. */
private const val STILL_DEADZONE_M = 10.0
/** A 10–18 m-es sávban (a régi holtzóna) csak független testmozgás-jelzéssel (gyorsulásmérő járásminta / lépésérzékelő) lépünk ki:
 *  a GPS-sodródás nem hoz létre lépéseket, így a kisebb zóna mellett sem kapaszkodik bele a hamis jelekbe. */
private const val UNCONFIRMED_ZONE_M = 18.0
private const val DEADZONE_ACC_K = 1.5
private const val DEADZONE_MAX_M = 30.0
private const val NOISE_K = 2.0
private const val WALK_MAX_ACC = 25.0
private const val SPEED_NOISE_FLOOR = 1.2
private const val SIGMA_A_MIN = 0.8
private const val SIGMA_A_MAX = 4.0
private const val GAP_RESET_MS = 60000L
private const val SPARSE_DT = 2.5
private const val DT_SAMPLES = 5
private const val DT_MAX_S = 20.0
private const val DOP_CHECK_MIN_MS = 5000L
private const val DOP_CHECK_FACTOR = 0.3
private const val DOP_CHECK_MAX_ACC = 20.0
private const val GO_FIX_ACC = 15.0
private const val ACQ_MAX_ACC = 25.0
private const val ACQ_MIN_FIXES = 5
private const val ACQ_MIN_MS = 12000L
private const val ACQ_MAX_MS = 20000L
private const val ACQ_MIN_FIXES_SPARSE = 3
private const val ACQ_INLIER_MIN_M = 8.0
private const val ACQ_INLIER_MAX_M = 20.0
private const val ACQ_INLIER_K = 1.5
private const val ACQ_MIN_SHARE = 0.6
private const val ACQ_MAX_RMS = 12.0
private const val ACQ_STEP_FIXES = 2
private const val CAND_MAX_ACC = 20.0
private const val CAND_NEAR_M = 7.0
private const val CAND_VISIT_M = 4.5
private const val CAND_AGREE_M = 7.0
private const val CAND_MIN_FIXES = 25
private const val CAND_MIN_MS = 120000L
private const val CAND_MAX_RMS = 4.5
private const val CAND_RMS_ACC_K = 0.75
private const val CAND_NEAR_RESET = 3
private const val CAND_NEAR_WIN_MS = 20000L
private const val CAND_START_FIXES = 8
private const val FAST_ACC_MAX = 5.0
private const val FAST_MIN_MS = 12000L
private const val FAST_MIN_FIXES = 8

// Jármű (autó): a beltéri sodródás elleni védelmek (holtzóna, testmozgás-bizonyíték, horgony-áthelyezés) itt nem kellenek,
// a kocsiban a GPS jó. Megállva (lámpa, dugó) a pont ott marad, nem ugrál; induláskor nem kell 18 m-t várni.
/** Ennyi Doppler-sebesség két egymást követő fixen már indulás (≈ 3,6 km/h). */
private const val VEH_GO_SPEED = 1.0
/** Sebességadat nélkül: ennyi (vagy a pontosság) távolodás a horgonytól, két egymást követő fixen. */
private const val VEH_POS_GO_M = 8.0
/** Induláskor ennyin belül a horgonyról indul a követés (nincs ugrás), messzebbről az aktuális pozícióról. */
private const val VEH_KEEP_START_M = 15.0
/** Ennyi egymást követő Doppler-állás után megállt (≈ 2 mp). */
private const val VEH_STOP_FIXES = 2

// Ideiglenes horgony: a gyenge (pontatlan / szétszórt) vagy „fagyott” (azonos koordinátát ismételgető) indítási klaszterre felvett
// horgony nem megbízható, ezért egy ideig gyorsabban korrigálható / áthelyezhető, mint a bevált horgony.
private const val PROV_MS = 90000L
private const val PROV_ACC = 10.0       // m: ennél pontatlanabb (medián) indítási fixekből álló horgony ideiglenes
private const val PROV_RMS = 5.0        // m: ennél szórtabb indítási klaszter ideiglenes
private const val FROZEN_RMS = 0.2      // m: ≥5 fix ennyin belül azonos = fagyott / ismételt pozíció, nem valódi mérés
private const val PROV_FAR_MS = 8000L   // ideiglenes horgonynál Doppler-állás mellett is elég ennyi tartós távoli mérés az áthelyezéshez
private const val PROV_FAST_MS = 6000L  // ideiglenes horgonynál a gyors korrekció ablaka
private const val FAST_DIST_K = 2.0
private const val FAST_NEAR_M = 5.5
private const val FAST_NEAR_K = 2.0
private const val SHOWN_EASE_MIN_M = 1.5
private const val M_LAT = 110540.0
// Mentett horgony (újranyitás): csak akkor veszi át, ha az ÚJ, friss mérésekből felvett klaszter is odaesik. Egyébként új horgony lesz.
private const val HINT_MAX_AGE_MS = 24 * 3600_000L   // ennél régebbi mentést nem használ
private const val HINT_MAX_RMS = 6.0                  // csak jó minőségű (szűk) friss klaszternél
private const val HINT_TOL_BASE = 2.0                 // elfogadási sugár = BASE + K · szórás, MIN..MAX közé szorítva
private const val HINT_TOL_K = 1.5
private const val HINT_TOL_MIN = 4.0
private const val HINT_TOL_MAX = 6.0                  // a szomszéd épület ennél általában távolabb van: oda nem zár be

// ───────── Belső adattípusok ─────────
private data class Vec(val x: Double, val y: Double)
/** Egy tengely Kalman-állapota (pozíció, sebesség, kovariancia). */
private class Axis(var p: Double, var v: Double, var Ppp: Double, var Ppv: Double, var Pvv: Double)
/** Súlyozott pont. */
private data class WP(val p: Vec, val w: Double)
/** A közelmúlt egy pontja (súly, idő, Doppler). */
private data class Rec(val p: Vec, val w: Double, val at: Long, val speed: Double?)
/** Indulási (kezdeti) gyűjtés egy pontja. */
private data class Acq(val p: Vec, val w: Double, val at: Long, val speed: Double?, val acc: Double)
/** Távoli pont álló módban (horgony-áthelyezés jelöltje). */
private data class Far(val p: Vec, val at: Long, val dopStill: Boolean, val dopplerKnown: Boolean, val afterGap: Boolean)
/** Távoli pont sebességadat nélkül. */
private data class PFar(val p: Vec, val at: Long, val acc: Double?)
/** Horgonykorrekció jelöltje. */
private data class Cand(val p: Vec, val at: Long, val acc: Double)
/** Pontfelhő: középpont, a hozzá tartozók, szórás. */
private class Cluster(val c: Vec, val inl: List<Acq>, val rms: Double)
/** A szűrő módja: kezdeti gyűjtés, mozgás, állás. */
private enum class Mode { INIT, MOVING, STILL }

// ───────── A szűrő ─────────
class DriftFilter {
    /** Mentett kezdőpont (újraindításkor innen indul). */
    private class Hint(val lat: Double, val lng: Double, val savedAt: Long)
    private var hint: Hint? = null
    /** Az előző futás horgonya. Nem ez lesz a horgony: csak az indításkor felvett friss klaszter dönthet arról, hogy egyezik-e vele. */
    fun seedAnchor(lat: Double, lng: Double, savedAt: Long) { hint = Hint(lat, lng, savedAt) }
    private var lat0 = 0.0; private var lng0 = 0.0; private var haveOrigin = false
    /** Földrajzi → helyi síkkoordináta (m). */
    private fun toXY(lat: Double, lng: Double) = Vec((lng - lng0) * cos(Math.toRadians(lat0)) * 111320.0, (lat - lat0) * M_LAT)
    /** Helyi síkkoordináta → földrajzi. */
    private fun toLL(v: Vec) = LatLng(lat0 + v.y / M_LAT, lng0 + v.x / (cos(Math.toRadians(lat0)) * 111320.0))

    private var mode = Mode.INIT
    private var kx: Axis? = null; private var ky: Axis? = null
    private var lastAt: Long? = null; private var lastSatAt: Long? = null; private var initRoughAt: Long? = null
    private var roughGapAt: Long? = null
    private var initFastHits = 0
    private var last: FilteredFix? = null
    private var lastBearing: Double? = null
    private var anchor = Vec(0.0, 0.0); private var shown = Vec(0.0, 0.0)
    private var rms2 = 36.0
    private var stillSince: Long? = null
    private var fastHist = ArrayList<Boolean>()
    // Egyetlen nagy Doppler-tüske beltérben nem elég a mozgás megállapításához.
    private var fastDopplerHist = ArrayList<Boolean>()
    private var far = ArrayList<Far>()
    private var pendingFar = ArrayList<PFar>()
    private var recent = ArrayList<Rec>()
    private var acq = ArrayList<Acq>()
    private var acqStepHits = 0
    private var initAt: Long? = null
    private var cand = ArrayList<Cand>()
    private var candMiss = 0
    private var candNear = ArrayList<Long>()
    private var dts = ArrayList<Double>()
    private var dopDistrust = false
    private var provisionalUntil = 0L
    private var note: String? = null
    // Testmozgás-főkönyv: a GPS-től független bizonyíték (járás-jelzés, hiteles Doppler-séta) összegzett ideje; ebből a megtehető út felső korlátja
    private var bodySec = 0.0
    private var bodyAt: Long? = null
    private var bodyAtAnchor = 0.0
    private var vehGo = ArrayList<Boolean>()
    private var vehStop = 0
    private var movedFast = false            // a mozgás közben gyors Doppler (autó / bicikli) is volt: a hosszú elmozdulás valódi
    /** Kötés: rövid ideig a régi horgonyhoz húzzuk vissza a pontot (beltéri ugrás ellen). */
    private data class Tether(val p: Vec, val rms2: Double, val since: Long, val leftAt: Long, val bodyAtLeave: Double)
    private var tether: Tether? = null       // az utolsó bevált álló horgony, ahonnan a követés elindult (ide tér vissza bizonyíték nélküli elcsúszás után)
    private var stepBlock = false          // a lépés-költségvetés épp elutasít egy elmozdulást (a naplóba egyszer kerül)

    /** Testmozgás-bizonyíték gyűjtése (lépés, járás). */
    private fun accrueBody(fix: RawFix, at: Long, walkDoppler: Boolean) {
        val prev = bodyAt; bodyAt = at
        if (prev == null) return
        val dt = min(10.0, (at - prev) / 1000.0); if (dt <= 0.0) return
        if (fix.stepping == true || walkDoppler) bodySec += dt
    }

    /** Szám egy tizedessel (naplóhoz). */
    private fun f1(x: Double) = String.format(Locale.US, "%.1f", x).replace('.', ',')
    /** Megjegyzés a kimenethez (mérésnapló). */
    private fun say(t: String) { note = if (note != null) "$note · $t" else t }

    // ───────── Kalman-segédek, súlyozott közép, klaszterezés ─────────
    private fun predict(a: Axis, dt: Double, sa: Double) {
        val q = sa * sa
        a.p += a.v * dt
        val ppp = a.Ppp + 2 * dt * a.Ppv + dt * dt * a.Pvv + q * dt.pow(4) / 4
        val ppv = a.Ppv + dt * a.Pvv + q * dt.pow(3) / 2
        val pvv = a.Pvv + q * dt * dt
        a.Ppp = ppp; a.Ppv = ppv; a.Pvv = pvv
    }
    /** Kalman-frissítés pozícióméréssel. */
    private fun updPos(a: Axis, z: Double, r: Double) {
        val s = a.Ppp + r; val kp = a.Ppp / s; val kv = a.Ppv / s; val y = z - a.p
        a.p += kp * y; a.v += kv * y
        val ppp = (1 - kp) * a.Ppp; val ppv = (1 - kp) * a.Ppv; val pvv = a.Pvv - kv * a.Ppv
        a.Ppp = ppp; a.Ppv = ppv; a.Pvv = pvv
    }
    /** Kalman-frissítés sebességméréssel (Doppler). */
    private fun updVel(a: Axis, z: Double, r: Double) {
        val s = a.Pvv + r; val kp = a.Ppv / s; val kv = a.Pvv / s; val y = z - a.v
        a.p += kp * y; a.v += kv * y
        val ppp = a.Ppp - kp * a.Ppv; val ppv = a.Ppv - kp * a.Pvv; val pvv = a.Pvv - kv * a.Pvv
        a.Ppp = ppp; a.Ppv = ppv; a.Pvv = pvv
    }
    /** Súlyozott átlag. */
    private fun wmean(pts: List<WP>): Vec {
        var sw = 0.0; var sx = 0.0; var sy = 0.0
        for (q in pts) { sw += q.w; sx += q.p.x * q.w; sy += q.p.y * q.w }
        return if (sw > 0) Vec(sx / sw, sy / sw) else Vec(0.0, 0.0)
    }
    /** Átlag. */
    private fun mean(pts: List<Vec>) = wmean(pts.map { WP(it, 1.0) })
    /** Súlyozott geometriai medián (kiugró pontokra érzéketlen). */
    private fun geoMedian(pts: List<WP>): Vec {
        var c = wmean(pts)
        for (i in 0 until 25) {
            var sw = 0.0; var sx = 0.0; var sy = 0.0
            for (q in pts) { val k = q.w / max(0.5, hypot(q.p.x - c.x, q.p.y - c.y)); sw += k; sx += q.p.x * k; sy += q.p.y * k }
            val n = Vec(sx / sw, sy / sw)
            val moved = hypot(n.x - c.x, n.y - c.y)
            c = n
            if (moved < 0.01) break
        }
        return c
    }
    /** Négyzetes középeltérés egy pont körül. */
    private fun rmsAround(pts: List<Vec>, c: Vec) = sqrt(pts.sumOf { (it.x - c.x).pow(2) + (it.y - c.y).pow(2) } / max(1, pts.size))

    /** A kezdeti gyűjtés legsűrűbb csoportja. */
    private fun acqCluster(pts: List<Acq>, minFixes: Int): Cluster? {
        if (pts.size < minFixes) return null
        val c0 = geoMedian(pts.map { WP(it.p, it.w) })
        val accs = pts.map { it.acc }.sorted()
        val thr = min(ACQ_INLIER_MAX_M, max(ACQ_INLIER_MIN_M, ACQ_INLIER_K * accs[accs.size / 2]))
        val inl = pts.filter { hypot(it.p.x - c0.x, it.p.y - c0.y) <= thr }
        if (inl.size < minFixes || inl.size < ACQ_MIN_SHARE * pts.size) return null
        if (inl.last().at - inl.first().at < ACQ_MIN_MS * 0.75) return null
        val c = wmean(inl.map { WP(it.p, it.w) })
        val rms = rmsAround(inl.map { it.p }, c)
        if (rms > ACQ_MAX_RMS) return null
        if (inl.any { it.speed == null || it.speed >= STILL_SPEED }) {   // sebességadat nélkül, vagy ha a Doppler mozgást mond: a nettó elmozdulás is számít (lassú séta ne legyen horgony)
            val third = max(1, inl.size / 3)
            val c1 = wmean(inl.take(third).map { WP(it.p, it.w) }); val c2 = wmean(inl.takeLast(third).map { WP(it.p, it.w) })
            if (hypot(c1.x - c2.x, c1.y - c2.y) > 3 + 0.5 * rms) return null
        }
        return Cluster(c, inl, rms)
    }
    /** Az indítási gyűjtés eleje és vége közti nettó elmozdulás a zajszint fölött van-e (a pozíciók is mozgást mutatnak). */
    private fun acqPositionsMoved(): Boolean {
        if (acq.size < 4 || acq.last().at - acq.first().at < 3000) return false
        val n = max(1, acq.size / 3)
        val c1 = wmean(acq.take(n).map { WP(it.p, it.w) }); val c2 = wmean(acq.takeLast(n).map { WP(it.p, it.w) })
        val spread = robustSpread(acq.map { it.p }, geoMedian(acq.map { WP(it.p, it.w) }))
        return hypot(c2.x - c1.x, c2.y - c1.y) >= max(4.0, 1.5 * spread)
    }
    /** A fixek tipikus időköze (medián). */
    private fun dtEst(): Double { if (dts.isEmpty()) return 1.0; val q = dts.sorted(); return q[q.size / 2] }
    /** Kiugrókra érzéketlen szórás. */
    private fun robustSpread(pts: List<Vec>, c: Vec): Double {
        val d = pts.map { hypot(it.x - c.x, it.y - c.y) }.sorted()
        val lim = max(6.0, 3 * d[d.size / 2])
        return rmsAround(pts.filter { hypot(it.x - c.x, it.y - c.y) <= lim }, c)
    }
    /** Lapos-e a jelöltfelhő (nem egy irányba nyúlik, tehát nem haladás). */
    private fun candFlat(pts: List<Vec>, rms: Double): Boolean {
        val n = pts.size / 3
        if (n < 2) return false
        val c1 = mean(pts.take(n)); val c2 = mean(pts.subList(n, 2 * n)); val c3 = mean(pts.takeLast(n))
        val tol = 1.5 + (2.5 * max(rms, 1.0)) / sqrt(n.toDouble())
        return hypot(c2.x - (c1.x + c3.x) / 2, c2.y - (c1.y + c3.y) / 2) <= tol && hypot(c3.x - c1.x, c3.y - c1.y) <= 2 * tol
    }
    /** A horgonykorrekció jelöltjeinek törlése. */
    private fun resetCand() { cand = ArrayList(); candMiss = 0; candNear = ArrayList() }
    /** A jelöltek középpontja. */
    private fun candCenter() = mean(cand.map { it.p })

    /** Kimenet összeállítása. */
    private fun emit(fix: RawFix, pos: LatLng, at: Long, hasSpeed: Boolean = false, speed: Double? = null, hasBearing: Boolean = false, bearing: Double? = null): FilteredFix {
        val still = mode == Mode.STILL
        val out = FilteredFix(
            lat = pos.lat, lng = pos.lng, acc = fix.acc, speed = if (hasSpeed) speed else fix.speed,
            bearing = if (hasBearing) bearing else fix.bearing, at = at, src = fix.src, stepping = fix.stepping,
            mode = if (still) "still" else "moving", stoppedSince = if (still) stillSince else null,
            note = note, anchor = if (still) toLL(anchor) else null, distrust = dopDistrust,
        )
        note = null
        last = out
        return out
    }
    /** Átváltás mozgásba (a Kalman a megadott pontról indul). */
    private fun toMoving(pos: Vec, posVar: Double) {
        mode = Mode.MOVING; stillSince = null; hint = null
        kx = Axis(pos.x, 0.0, posVar, 0.0, 4.0); ky = Axis(pos.y, 0.0, posVar, 0.0, 4.0)
        fastHist = ArrayList(); fastDopplerHist = ArrayList(); far = ArrayList(); pendingFar = ArrayList(); recent = ArrayList(); acq = ArrayList(); acqStepHits = 0; resetCand()
    }
    /** Átváltás állásba (horgony, szórás, mióta). */
    private fun toStill(pos: Vec, spread2: Double, since: Long) {
        mode = Mode.STILL; stillSince = since; provisionalUntil = 0L; bodyAtAnchor = bodySec; vehGo = ArrayList(); vehStop = 0
        anchor = pos; shown = pos
        rms2 = max(spread2, 9.0)
        fastHist = ArrayList(); fastDopplerHist = ArrayList(); far = ArrayList(); pendingFar = ArrayList(); acq = ArrayList(); acqStepHits = 0; resetCand()
    }

    // ───────── filter(): egy fix feldolgozása ─────────
    fun filter(fix: RawFix): FilteredFix {
        val at = fix.at ?: System.currentTimeMillis()
        val prevLast = last
        // Azonos / régebbi időbélyegű fixet az engine eldobja (különben az állapot ideje visszalépne, és elfogyasztaná a küldési időkeretet)
        if (lastAt != null && at <= lastAt!! && prevLast != null) return prevLast.copy(dropped = true)
        // 1) Pontosság-hierarchia
        val satQuality = fix.src != "network" && fix.acc != null && fix.acc < SAT_ACC
        val rough = fix.src == "network" || fix.acc == null || fix.acc > ROUGH_ACC
        val satFresh = lastSatAt != null && at - lastSatAt!! < SAT_FRESH_MS
        if (rough && satFresh && prevLast != null) return prevLast.copy(at = at, note = null, dropped = true)
        if (lastAt != null && at - lastAt!! > GAP_RESET_MS && rough && prevLast != null) {
            if (roughGapAt == null) roughGapAt = at
            if (at - roughGapAt!! < ROUGH_RESEED_MS) return prevLast.copy(at = at, note = null, dropped = true)
        } else roughGapAt = null
        if (satQuality) lastSatAt = max(lastSatAt ?: at, at)

        if (!haveOrigin) { lat0 = fix.lat; lng0 = fix.lng; haveOrigin = true }
        val z = toXY(fix.lat, fix.lng)
        val sigma = max(ACC_FLOOR, (fix.acc ?: 15.0) * ACC_TRUST)
        val w = 1 / (sigma * sigma)
        val dt = if (lastAt == null) 1.0 else min(30.0, max(0.2, (at - lastAt!!) / 1000.0))
        var sp: Double? = if (fix.speed != null && fix.speed.isFinite() && fix.src != "network") fix.speed else null
        if (sp != null && fix.speedAcc != null && fix.speedAcc > 1) {
            // Gyalogos sebességnél a bizonytalan Doppler gyakran hamis; autóban és nagy sebességnél a relatív pontosság számít
            val keep = (fix.vehicle == true && fix.speedAcc <= max(2.5, 0.5 * sp)) || (sp >= 5.0 && fix.speedAcc <= 0.4 * sp)
            if (!keep) sp = null
        }
        val dopplerOk = sp != null && (fix.acc == null || fix.acc <= ROUGH_ACC)
        if (fix.bearing != null && fix.bearing.isFinite() && (sp == null || sp > 1)) lastBearing = fix.bearing
        val prevAt = lastAt
        if (prevAt != null) {
            val gap = (at - prevAt) / 1000.0
            if (gap <= DT_MAX_S) { dts.add(max(0.2, gap)); if (dts.size > DT_SAMPLES) dts.removeAt(0) }
        }
        val dtS = dtEst(); val sparse = dtS >= SPARSE_DT

        // 2) Indítás
        if (mode == Mode.INIT) {
            if (rough && (initRoughAt == null || at - initRoughAt!! < INIT_ROUGH_MS)) {
                if (initRoughAt == null) initRoughAt = at
                lastAt = at
                return emit(fix, LatLng(fix.lat, fix.lng), at)
            }
            lastAt = at
            // Egyetlen Doppler-fix nem elég a mozgáshoz (újraindítás / képernyőfeloldás utáni első fix gyakran hamis sebességet ad): két egymást követő kell
            if (sp != null && sp >= STILL_SPEED) initFastHits++ else initFastHits = 0
            if (rough) {
                say("Indításkor csak durva (hálózati) jel van: nincs horgony, a Kalman-szűrő viszi")
                toMoving(z, sigma * sigma)
                return emit(fix, LatLng(fix.lat, fix.lng), at)
            }
            if (initAt == null) initAt = at
            if (fix.acc != null && fix.acc <= ACQ_MAX_ACC) {
                acq.add(Acq(z, w, at, sp, fix.acc))
                if (acq.size > 40) acq.removeAt(0)
                if (sp == null && fix.stepping == true) acqStepHits++
            }
            val est = if (acq.isNotEmpty()) geoMedian(acq.map { WP(it.p, it.w) }) else z
            // A tartós Doppler-sebesség önmagában nem bizonyíték: az olcsó telefonok állva is 1–2 m/s-ot jelentenek.
            // Induláskor mozgás csak akkor, ha jármű-sebesség, lépésjelzés vagy a pozíciók tényleges elmozdulása is igazolja;
            // különben gyűjtünk tovább, és ha a pozíciók állnak, a Doppler megcáfolva (dopDistrust) és a horgony felvehető.
            if (initFastHits >= 2 && (sp!! >= FAST_SPEED || fix.stepping == true || acqPositionsMoved())) {
                say("Indításkor már mozgást mér a Doppler (${f1((sp ?: 0.0) * 3.6)} km/h): nincs horgony")
                toMoving(z, sigma * sigma)
                return emit(fix, LatLng(fix.lat, fix.lng), at)
            }
            if (acqStepHits >= ACQ_STEP_FIXES && hypot(z.x - acq[0].p.x, z.y - acq[0].p.y) >= STILL_DEADZONE_M) {
                say("Indításkor járás-jelzés és ${f1(STILL_DEADZONE_M)} m-nél nagyobb elmozdulás: mozgásnak veszi"); toMoving(est, sigma * sigma); return emit(fix, toLL(est), at)
            }
            val cl = acqCluster(acq, if (sparse) ACQ_MIN_FIXES_SPARSE else ACQ_MIN_FIXES)
            if (cl != null && at - acq[0].at >= ACQ_MIN_MS) {
                say("Horgony felvéve indításkor: ${cl.inl.size} egyező fix, szórás ${f1(cl.rms)} m")
                val fakeDop = cl.inl.mapNotNull { it.speed }.filter { it >= STILL_SPEED }.maxOrNull()
                if (fakeDop != null && fakeDop < FAST_SPEED) {
                    dopDistrust = true; initFastHits = 0
                    say("A Doppler ${f1(fakeDop * 3.6)} km/h-t mond, de a pozíciók nem mozdulnak: nem vesszük figyelembe")
                }
                var center = cl.c
                val h = hint; hint = null
                if (h != null && cl.rms <= HINT_MAX_RMS && at - h.savedAt in 0..HINT_MAX_AGE_MS) {
                    val hv = toXY(h.lat, h.lng); val d = hypot(cl.c.x - hv.x, cl.c.y - hv.y)
                    val tol = (HINT_TOL_BASE + HINT_TOL_K * cl.rms).coerceIn(HINT_TOL_MIN, HINT_TOL_MAX)
                    if (d <= tol) { center = hv; say("egyezik a mentett horgonnyal (${f1(d)} m eltérés ≤ ${f1(tol)} m): azt tartja") }
                    else say("a mentett horgony ${f1(d)} m-re van (> ${f1(tol)} m): nem egyezik, az új marad")
                }
                toStill(center, cl.rms * cl.rms, cl.inl[0].at)
                val medAcc = cl.inl.map { it.acc }.sorted().let { it[it.size / 2] }
                val frozen = cl.inl.size >= 5 && cl.rms < FROZEN_RMS
                if (frozen || medAcc > PROV_ACC || cl.rms > PROV_RMS) {
                    provisionalUntil = at + PROV_MS
                    say("Ideiglenes horgony (${if (frozen) "azonos koordinátát ismétlő jel" else "gyenge indítási pontosság: ±${f1(medAcc)} m, szórás ${f1(cl.rms)} m"}): gyorsabban korrigálható")
                }
                recent = ArrayList(cl.inl.takeLast(8).map { Rec(it.p, it.w, it.at, it.speed) })
                return emit(fix, toLL(shown), at, hasSpeed = true, speed = 0.0)
            }
            if (at - initAt!! >= max(ACQ_MAX_MS.toDouble(), 8 * dtS * 1000).toLong()) {
                // Szórt (pl. beltéri) jel, de semmi sem utal mozgásra (se Doppler, se lépés, se tényleges elmozdulás): álló helyzet
                // ideiglenes horgonnyal a mediánon (gyorsan korrigálható) – nem „mozgás”, ami hamis indulást / utat jelezne
                if (acq.size >= 3 && initFastHits < 2 && acqStepHits < ACQ_STEP_FIXES && !acqPositionsMoved()) {
                    val rms = sqrt(acq.sumOf { (it.p.x - est.x).pow(2) + (it.p.y - est.y).pow(2) } / acq.size)
                    say("Indításkor 20 s alatt sem állt össze stabil klaszter, de mozgásjel nincs: ideiglenes horgony a mediánon (szórás ${f1(rms)} m)")
                    toStill(est, max(rms * rms, 25.0), acq[0].at)
                    provisionalUntil = at + PROV_MS
                    recent = ArrayList(acq.takeLast(8).map { Rec(it.p, it.w, it.at, it.speed) })
                    return emit(fix, toLL(shown), at, hasSpeed = true, speed = 0.0)
                }
                say("Indításkor sem 20 s alatt nem állt össze stabil klaszter, és mozgásjel is van: a Kalman-szűrő viszi tovább")
                toMoving(est, sigma * sigma); return emit(fix, toLL(est), at)
            }
            return emit(fix, toLL(est), at, hasSpeed = true, speed = null)
        }

        /* ---------- ÁLLÁS ---------- */
        // ───────── 3a) Állás járműben: szoros rögzítés, azonnali indulás ─────────
        if (mode == Mode.STILL && fix.vehicle == true) {
            val d = hypot(z.x - anchor.x, z.y - anchor.y)
            val acc = fix.acc ?: 99.0
            val prev = recent.lastOrNull()
            recent.add(Rec(z, w, at, sp)); if (recent.size > 8) recent.removeAt(0)
            accrueBody(fix, at, false)
            val fast = dopplerOk && sp!! >= FAST_SPEED && acc <= 20.0
            val dopGo = dopplerOk && sp!! >= VEH_GO_SPEED && acc <= 25.0
            // Sebességadat nélkül: tartós távolodás a horgonytól (két egymást követő fixen), és a két fix között is haladás
            val need = max(VEH_POS_GO_M, acc)
            val posGo = !dopplerOk && d >= need && prev != null && hypot(prev.p.x - anchor.x, prev.p.y - anchor.y) >= 0.5 * need &&
                hypot(z.x - prev.p.x, z.y - prev.p.y) >= 1.0
            vehGo.add(dopGo || posGo); if (vehGo.size > 2) vehGo.removeAt(0)
            if (!fast && !(vehGo.size == 2 && vehGo.all { it })) {
                shown = anchor
                lastAt = at
                return emit(fix, toLL(anchor), at, hasSpeed = true, speed = 0.0, hasBearing = true, bearing = lastBearing)
            }
            say(if (fast) "Jármű: indulás (${f1(sp!! * 3.6)} km/h)" else "Jármű: indulás (${if (dopGo) "Doppler ${f1(sp!! * 3.6)} km/h" else "${f1(d)} m elmozdulás"})")
            val v0 = if (sp != null && fix.bearing != null && sp >= VEH_GO_SPEED)
                Vec(sp * sin(Math.toRadians(fix.bearing)), sp * cos(Math.toRadians(fix.bearing))) else Vec(0.0, 0.0)
            tether = null; movedFast = fast
            toMoving(if (d <= VEH_KEEP_START_M) anchor else z, max(rms2, 9.0))
            kx!!.v = v0.x; ky!!.v = v0.y
        }

        // ───────── 3) Állás: horgony tartása, korrekció, kilépés bizonyítékkal ─────────
        if (mode == Mode.STILL) {
            val d = hypot(z.x - anchor.x, z.y - anchor.y)
            val rms = min(20.0, sqrt(rms2))
            recent.add(Rec(z, w, at, sp)); if (recent.size > 8) recent.removeAt(0)
            val dopStill = dopplerOk && sp!! < STILL_SPEED
            accrueBody(fix, at, dopplerOk && sp!! >= 1.0 && !dopDistrust)
            if (dopStill || (dopplerOk && sp!! >= FAST_SPEED)) dopDistrust = false

            val previous = if (recent.size >= 2) recent[recent.size - 2] else null
            val stepDistance = if (previous != null) hypot(z.x - previous.p.x, z.y - previous.p.y) else 0.0
            val back = recent[max(0, recent.size - 6)]
            // Rövid (1–2 fixből álló) valódi gyalogos elmozdulást is észlelünk, de a helyben ingadozó GPS-zaj nem elég:
            // kell legalább 1,5 m horgonytól való távolság és mérhető fix-közi haladás, vagy hosszabb, összegzett elmozdulás.
            // Lépésjelzés + köztes Doppler esetén legalább 4 egymást követő pozícióból való, egyirányú előrehaladást kérünk.
            val walkWindow = recent.takeLast(4)
            var progressiveWalk = false
            if (walkWindow.size == 4) {
                val first = walkWindow[0].p; val last = walkWindow[3].p
                val vx = last.x - first.x; val vy = last.y - first.y
                val length = hypot(vx, vy)
                if (length >= max(1.2, 0.2 * (fix.acc ?: 6.0))) {
                    val ux = vx / length; val uy = vy / length
                    val projections = walkWindow.map { (it.p.x - first.x) * ux + (it.p.y - first.y) * uy }
                    val forwardSteps = projections.drop(1).filterIndexed { i, v -> v - projections[i] >= 0.2 }.size
                    val lateral = sqrt(walkWindow.sumOf { r ->
                        val cross = -(r.p.x - first.x) * uy + (r.p.y - first.y) * ux
                        cross * cross
                    } / walkWindow.size)
                    progressiveWalk = forwardSteps >= 3 &&
                        projections.withIndex().all { (i, v) -> i == 0 || v >= projections[i - 1] - 0.2 } && lateral <= 0.6 * length
                }
            }
            val stepping = fix.stepping == true
            fastDopplerHist.add(dopplerOk && sp!! >= FAST_SPEED && (fix.acc ?: 999.0) <= 25.0)
            if (fastDopplerHist.size > 3) fastDopplerHist.removeAt(0)
            val movedRecently = recent.size >= 2 && (
                // Sebességadat nélküli kétfixes lépésjelzés: nincs Doppler, ezért a horgonyhoz viszonyított elmozdulás is elfogadható.
                (stepping && !dopplerOk && d >= 0.75 && stepDistance >= 0.65) ||
                // A nem lépésjelzéses Doppler/pozíciós ág marad, a lépéses köztes tartományban a többfixes, iránytartó bizonyíték dönt.
                (!stepping && d >= max(1.5, 0.25 * (fix.acc ?: 6.0)) && stepDistance >= 0.65) ||
                (if (stepping && dopplerOk) progressiveWalk
                 else (recent.size >= 4 && hypot(z.x - back.p.x, z.y - back.p.y) >= max(STEP_MOVE_MIN_M, STEP_MOVE_ACC_K * (fix.acc ?: 6.0))))
            )
            // A Doppler önmagában csak megerősítésre váró jelölt: az 1,4 m/s körüli, helyben is gyakori hamis Doppler
            // csak pozíciós megerősítéssel számít; a 1,3 m/s-os gyalogos küszöbteszt megmarad.
            val dopGo = dopplerOk && sp!! >= GO_SPEED && !(dopDistrust && sp < FAST_SPEED) &&
                (sp < 1.4 || movedRecently || stepping)
            // Sebességadat nélkül két lépésjelzés elég, ha a második fix már tényleges elmozdulást mutat.
            val stepEv = stepping && !dopStill && (!dopplerOk || movedRecently)
            fastHist.add(dopGo || stepEv); if (fastHist.size > 3) fastHist.removeAt(0)
            // Két független, jó minőségű érzékelő (Doppler + lépés) egyetlen fixből indíthat.
            val bothSensors = dopGo && stepping && (fix.acc ?: 999.0) <= GO_FIX_ACC && sp!! >= 1.3
            // Holtzóna: a járás-jelzés / séta-sebesség / kis elmozdulás önmagában nem visz ki az állásból, amíg a pozíció a horgony körüli
            // ~10 m-es körön belül (10–18 m között csak testmozgás-jelzéssel) van (a hibás GPS-jel és a helyben rázkódó telefon így nem látszik mozgásnak, a jelölő nem csúszkál).
            val deadZone = max(STILL_DEADZONE_M, min(DEADZONE_MAX_M, DEADZONE_ACC_K * (fix.acc ?: 10.0)))
            val outsideZone = d >= deadZone && (d >= UNCONFIRMED_ZONE_M || stepping)
            // Gyors Doppler csak két egymást követő, megfelelő pontosságú fix és
            // a horgonytól mért tényleges pozíciós elmozdulás mellett oldhatja fel az álló horgonyt.
            // Ez kiszűri az ablak melletti multipath okozta sebességtüskéket.
            val confirmedFastMove = fastDopplerHist.takeLast(2).let { it.size == 2 && it.all { hit -> hit } } && outsideZone && movedRecently
            var leave = (outsideZone && ((fastHist.count { it } >= GO_FIXES && movedRecently) || bothSensors)) || confirmedFastMove
            // Lépés-költségvetés: lépésérzékelővel a gyalog megtett út legfeljebb lépésszám · 1,1 m (+ a GPS-bizonytalanság). Ha a GPS ennél
            // messzebbi elmozdulást mutat (és nincs gyors Doppler), az nem járás, hanem beltéri GPS-sodródás: a pont marad, nincs kilépés.
            val fastDop = dopplerOk && sp!! >= FAST_SPEED
            val physStill = fix.physStill == true
            // Bizonyíték-költségvetés (lépésérzékelő nélkül is): a horgony felvétele óta gyűjtött testmozgás-idő · 2 m/s; ha a telefon épp fizikailag
            // mozdulatlan, a bizonyíték nulla. Bizonyíték nélküli, 150 m-nél kisebb elmozdulás beltéri sodródás: nem indulás, nem áthelyeződés.
            val bodyM = if (physStill) 0.0 else if (fix.steps != null) fix.steps * STEP_LEN_MAX else max(0.0, bodySec - bodyAtAnchor) * WALK_MPS_MAX
            val walkBudget = bodyM + max(10.0, fix.acc ?: 10.0)
            val unsupported = d > walkBudget && !fastDop && (physStill || d < FREE_JUMP_M)
            val impossibleJump = at >= provisionalUntil && unsupported && (far.isEmpty() || at - far[0].at < ESCAPE_MS)
            if (leave && unsupported) {
                leave = false
                if (!stepBlock) { stepBlock = true; say("Sodródás: ${f1(d)} m-es elmozdulás, de csak ~${f1(bodyM)} m testmozgás-bizonyíték: nem indulás") }
            } else if (!impossibleJump) stepBlock = false
            val walkLeave = leave && !(dopplerOk && sp!! >= FAST_SPEED)
            var relocate: Vec? = null
            var why = if (leave) {
                if (confirmedFastMove) "megerősített gyors Doppler és pozíciós elmozdulás (${f1(sp!! * 3.6)} km/h)"
                else if (bothSensors) "Doppler és járás-jelzés együtt"
                else "Doppler/járás-jelzés az utolsó 3 fixből ${fastHist.count { it }}-on"
            } else ""
            // Durva fix (pl. mobilcella, acc ≥ 100 m) csak akkor „távoli”, ha a horgonytól mért távolsága meghaladja a saját bizonytalanságát is
            val farThr = max(max(FAR_M, 3 * min(25.0, max(fix.acc ?: 15.0, rms))), fix.acc ?: 0.0)
            if (!leave) {
                if (d > farThr) {
                    if (far.isNotEmpty()) { val fc = mean(far.map { it.p }); if (hypot(z.x - fc.x, z.y - fc.y) > FAR_AGREE_M) far = ArrayList() }
                    far.add(Far(z, at, dopStill, dopplerOk, prevAt != null && at - prevAt > 20000))
                    val allStill = far.all { it.dopStill }
                    val allNoDoppler = far.all { !it.dopplerKnown }
                    val afterGapPair = allNoDoppler && far[0].afterGap && far.size >= 2
                    // Hosszú szünet utáni két távoli fix sem fogadható el bizonyíték nélkül, ha az elmozdulás beltéri sodródásnak is elmegy (a gyenge telefon
                    // GPS-e 20+ s-ra kiesik, majd a szomszéd telekre ugrik); nagy (150 m+) vagy bizonyítékkal alátámasztott elmozdulás átmegy.
                    val noSpeedCluster = allNoDoppler && !impossibleJump && (afterGapPair || far.size >= 3)
                    val farStillMs = if (at < provisionalUntil) PROV_FAR_MS else FAR_STILL_MS
                    val stillCount = if (at < provisionalUntil) max(3, min(15, ceil(farStillMs / 1000.0 / dtS).toInt())) else min(15, ceil(farStillMs / 1000.0 / dtS).toInt())
                    // Doppler-állásnál továbbra is 45 s védelem kell a tartós multipath ellen. Sebességadat hiányában három egyező
                    // távoli fix elég; hosszú GPS-kiesés után két egyező fix is elég a követés helyreállításához.
                    if ((allStill && far.size >= stillCount && at - far[0].at >= farStillMs && !impossibleJump) || noSpeedCluster) {
                        relocate = mean(far.map { it.p })
                        leave = true
                        why = "a pozíció tartósan ${f1(hypot(relocate.x - anchor.x, relocate.y - anchor.y))} m-re van a horgonytól (${far.size} egyező fix)"
                    }
                } else if (d < farThr * 0.6) far = ArrayList()
            }

            if (!leave && !dopStill && (fix.acc ?: 999.0) <= WALK_MAX_ACC && recent.size >= 4) {
                val r4 = recent.takeLast(4)
                if (r4[3].at - r4[0].at <= max(8000.0, 3.5 * dtS * 1000)) {
                    val c = wmean(r4.map { WP(it.p, it.w) })
                    val dir = Vec(c.x - anchor.x, c.y - anchor.y)
                    val dl = hypot(dir.x, dir.y)
                    val thr = max(max(WALK_EXIT_METERS, deadZone), NOISE_K * rms)
                    if (dl >= thr) {
                        val u = Vec(dir.x / dl, dir.y / dl)
                        val proj = r4.map { (it.p.x - anchor.x) * u.x + (it.p.y - anchor.y) * u.y }
                        val lat = r4.map { abs(-(it.p.x - anchor.x) * u.y + (it.p.y - anchor.y) * u.x) }
                        val lateral = sqrt(lat.sumOf { it * it } / lat.size)
                        val persistent = proj.sorted()[1] >= 0.5 * thr
                        leave = persistent && proj[3] >= proj[0] + 1 && proj[3] >= thr && lateral <= 0.6 * dl
                        if (leave && dl > walkBudget && !fastDop && (physStill || dl < FREE_JUMP_M)) leave = false   // bizonyíték nélkül nem gyalogolt ennyit: sodródás
                        if (leave) { relocate = c; why = "tartós, egyirányú elmozdulás ${f1(dl)} m (sebességadat nélkül)" }
                    }
                }
            }

            if (!leave) {
                val walkEv = dopGo || stepEv
                if (fix.src != "network" && (fix.acc ?: 999.0) <= CAND_MAX_ACC && !walkEv) {
                    val nearThr = if ((fix.acc ?: 999.0) <= FAST_ACC_MAX) max(FAST_NEAR_M, FAST_NEAR_K * (fix.acc ?: 3.0)) else max(CAND_NEAR_M, fix.acc ?: 10.0)
                    val visitThr = max(CAND_VISIT_M, 0.6 * (fix.acc ?: 10.0))
                    if (d >= nearThr && d < farThr) {
                        if (cand.isEmpty()) cand.add(Cand(z, at, fix.acc ?: 10.0))
                        else {
                            val cc = candCenter()
                            if (hypot(z.x - cc.x, z.y - cc.y) <= CAND_AGREE_M) cand.add(Cand(z, at, fix.acc ?: 10.0))
                            else if (++candMiss > 2 + 0.25 * cand.size) { resetCand(); cand.add(Cand(z, at, fix.acc ?: 10.0)) }
                        }
                        if (cand.size > 300) cand.removeAt(0)
                    } else if (d < visitThr && cand.isNotEmpty()) {
                        val win = max(CAND_NEAR_WIN_MS.toDouble(), 4 * dtS * 1000)
                        candNear = ArrayList(candNear.filter { at - it <= win }); candNear.add(at)
                        if (candNear.size >= (if (dtS >= 2) 2 else CAND_NEAR_RESET)) resetCand()
                    }
                    val inCluster = cand.isNotEmpty() && cand.last().at == at
                    if (cand.isNotEmpty()) {
                        val good = cand.filter { it.acc <= FAST_ACC_MAX }
                        val fastMs = if (at < provisionalUntil) PROV_FAST_MS else FAST_MIN_MS
                        val fastMin = max(5, min(FAST_MIN_FIXES, floor(0.8 * fastMs / 1000 / dtS).toInt()))
                        if (inCluster && good.size >= fastMin && at - good[0].at >= fastMs && at - good.last().at <= 5000) {
                            val gc = mean(good.map { it.p })
                            val grms = rmsAround(good.map { it.p }, gc); val gmv = hypot(gc.x - anchor.x, gc.y - anchor.y)
                            val ga = good.map { it.acc }.sorted(); val gacc = ga[good.size / 2]
                            if (gmv >= max(FAST_NEAR_M, FAST_DIST_K * gacc) && grms <= max(2.0, CAND_RMS_ACC_K * gacc) && candFlat(good.map { it.p }, grms)) {
                                say("Gyors horgonykorrekció ${f1(gmv)} m-rel: ${good.size} pontos fix (±${gacc.toInt()} m) ${((at - good[0].at) / 1000.0).roundToLong()} s alatt")
                                anchor = gc; resetCand(); far = ArrayList()
                            }
                        }
                    }
                    val candMin = max(8, min(CAND_MIN_FIXES, floor(0.8 * CAND_MIN_MS / 1000 / dtS).toInt()))
                    if (inCluster && cand.size >= candMin && at - cand[0].at >= CAND_MIN_MS) {
                        val cc = candCenter()
                        val crms = rmsAround(cand.map { it.p }, cc); val mv = hypot(cc.x - anchor.x, cc.y - anchor.y)
                        val accs = cand.map { it.acc }.sorted()
                        val rmsLimit = max(CAND_MAX_RMS, CAND_RMS_ACC_K * accs[accs.size / 2])
                        // Bevált (nem ideiglenes) horgonyt a lassú korrekció csak a bizonytalan sávon túl mozgatja: a 7–18 m-es, 2 percig
                        // „stabil” eltolódás beltéren szinte mindig GPS-sodródás (valódi elmozdulást a járás-jelzéses kilépés kezeli).
                        val trusted = at >= provisionalUntil
                        if (crms <= rmsLimit && candFlat(cand.map { it.p }, crms) && (!trusted || mv >= UNCONFIRMED_ZONE_M)) {
                            say("Horgonykorrekció ${f1(mv)} m-rel: ${cand.size} egyező fix ${((at - cand[0].at) / 1000.0).roundToLong()} s alatt")
                            anchor = cc; resetCand(); far = ArrayList()
                        }
                    }
                }
                val gap = hypot(anchor.x - shown.x, anchor.y - shown.y)
                if (gap > 0) {
                    val step = min(gap, max(SHOWN_EASE_MIN_M, 0.25 * gap))
                    shown = if (step >= gap) anchor else Vec(shown.x + (anchor.x - shown.x) * step / gap, shown.y + (anchor.y - shown.y) * step / gap)
                }
                val dl = min(d, 1.5 * rms + 3)
                rms2 = 0.95 * rms2 + 0.05 * dl * dl
                lastAt = at
                return emit(fix, toLL(shown), at, hasSpeed = true, speed = 0.0, hasBearing = true, bearing = lastBearing)
            }

            // Kilépés
            say("Kilépés az állásból: $why")
            if (relocate != null && far.isNotEmpty() && far.all { it.dopStill || !it.dopplerKnown }) {
                say("Áthelyeződés ${f1(hypot(relocate.x - anchor.x, relocate.y - anchor.y))} m-rel (a Doppler végig állást mondott)")
                val relDist = hypot(relocate.x - anchor.x, relocate.y - anchor.y)
                toStill(relocate, rms2, far[0].at)
                if (relDist > walkBudget) provisionalUntil = at + PROV_MS   // bizonyíték nélküli áthelyezés: ideiglenes, gyorsan visszajavítható
                lastAt = at
                return emit(fix, toLL(shown), at, hasSpeed = true, speed = 0.0, hasBearing = true, bearing = lastBearing)
            }
            val v0 = if (sp != null && fix.bearing != null && sp >= GO_SPEED)
                Vec(sp * sin(Math.toRadians(fix.bearing)), sp * cos(Math.toRadians(fix.bearing))) else Vec(0.0, 0.0)
            // Holtzónán túli járásnál az aktuális pozícióról indul a követés (nem a ~18 m-re lévő horgonyról), így nincs visszacsúszás
            var start: Vec = relocate ?: if (walkLeave || confirmedFastMove) z else anchor   // megerősített gyors mozgásnál a horgony már ≥ holtzóna-távolságra van
            var startVar = if (relocate != null) sigma * sigma else max(rms2, 9.0)
            if (relocate == null && cand.size >= CAND_START_FIXES && at - cand.last().at <= 15000) {
                val cc = candCenter(); val cr = rmsAround(cand.map { it.p }, cc)
                if (cr <= CAND_MAX_RMS) { start = cc; startVar = max(cr * cr, 9.0) }
            }
            val ss = stillSince
            if (ss != null && at - ss >= TETHER_MIN_STILL_MS && at >= provisionalUntil) tether = Tether(anchor, rms2, ss, at, bodySec)
            movedFast = false
            toMoving(start, startVar)
            kx!!.v = v0.x; ky!!.v = v0.y
        }

        /* ---------- MOZGÁS (Kalman) ---------- */
        // ───────── 4) Mozgás: Kalman-követés, állásba lépés ─────────
        if (prevAt != null && at - prevAt > GAP_RESET_MS) { say("Hosszú jelszünet után a követés újraindult"); toMoving(z, sigma * sigma) }
        accrueBody(fix, at, dopplerOk && sp != null && sp >= 1.0 && !dopDistrust)
        if (dopplerOk && sp != null && sp >= FAST_SPEED) movedFast = true
        val distrustBefore = dopDistrust; val sp0 = sp
        if (sp != null && sp < STILL_SPEED) dopDistrust = false
        else if (sp != null && sp >= FAST_SPEED) dopDistrust = false
        else if (sp != null && fix.stepping != true && (fix.acc ?: 999.0) <= DOP_CHECK_MAX_ACC) {
            val span = max(8000.0, 3 * dtS * 1000)
            val pts = recent.filter { at - it.at <= span }.map { it.p to it.at } + (z to at)
            var verdict = "unknown"
            if (pts.size >= 5 && at - pts[0].second >= DOP_CHECK_MIN_MS) {
                val n = max(1, pts.size / 3)
                val head = pts.take(n); val tail = pts.takeLast(n)
                val c1 = mean(head.map { it.first }); val c2 = mean(tail.map { it.first })
                val el = (tail.sumOf { it.second.toDouble() } / n - head.sumOf { it.second.toDouble() } / n) / 1000
                if (el >= 3) {
                    val margin = max(max(2.0, DOP_CHECK_FACTOR * sp * el), 1.2 * robustSpread(pts.map { it.first }, geoMedian(pts.map { WP(it.first, 1.0) })))
                    val disp = hypot(c2.x - c1.x, c2.y - c1.y)
                    verdict = if (disp < margin) "bad" else if (disp >= 1.5 * margin) "ok" else "unknown"
                }
            }
            if (verdict == "bad") dopDistrust = true else if (verdict == "ok") dopDistrust = false
            if (sp >= GO_SPEED && dopDistrust) sp = 0.0
        }
        if (!distrustBefore && dopDistrust) say("A Doppler ${f1(sp0!! * 3.6)} km/h-t mond, de a pozíciók nem mozdulnak: nem vesszük figyelembe")
        else if (distrustBefore && !dopDistrust) say("A Doppler újra hiteles")
        val kxx = kx!!; val kyy = ky!!
        val v = hypot(kxx.v, kyy.v)
        val sa = min(SIGMA_A_MAX, max(SIGMA_A_MIN, 0.5 + 0.35 * v))
        predict(kxx, dt, sa); predict(kyy, dt, sa)
        val rm = sigma * sigma
        val nis = (z.x - kxx.p).pow(2) / (kxx.Ppp + rm) + (z.y - kyy.p).pow(2) / (kyy.Ppp + rm)
        val supported = sp != null && sp >= 2
        if (nis > 16 && !supported) {
            val pl = pendingFar.lastOrNull()
            if (pl != null && hypot(z.x - pl.p.x, z.y - pl.p.y) <= FAR_AGREE_M) pendingFar.add(PFar(z, at, fix.acc))
            else pendingFar = arrayListOf(PFar(z, at, fix.acc))
            val pg = pendingFar.filter { it.acc != null && it.acc <= 25 }
            if (pg.size >= 3 && pg.last().at - pg[0].at >= 5000) {
                val j = mean(pg.map { it.p })
                kxx.p = j.x; kyy.p = j.y; kxx.v = 0.0; kyy.v = 0.0; kxx.Ppp = rm; kyy.Ppp = rm; kxx.Pvv = 4.0; kyy.Pvv = 4.0; kxx.Ppv = 0.0; kyy.Ppv = 0.0
                say("Pozícióugrás elfogadva (${pg.size} egyező fix, ${((pg.last().at - pg[0].at) / 1000.0).roundToLong()} s)")
                pendingFar = ArrayList(); recent = ArrayList(); lastAt = at
                return emit(fix, toLL(j), at, hasSpeed = true, speed = sp ?: 0.0, hasBearing = true, bearing = fix.bearing ?: lastBearing)
            }
            say("Kiugró fix visszatartva (tartós klaszter megerősítésére vár)")
            lastAt = at
            return emit(fix, toLL(Vec(kxx.p, kyy.p)), at, hasSpeed = true, speed = sp ?: hypot(kxx.v, kyy.v), hasBearing = true, bearing = fix.bearing ?: lastBearing)
        }
        pendingFar = ArrayList()
        updPos(kxx, z.x, rm); updPos(kyy, z.y, rm)
        if (sp != null) {
            if (sp >= 0.7 && fix.bearing != null && fix.bearing.isFinite()) {
                val b = Math.toRadians(fix.bearing); val r = 0.8 * 0.8 + (0.15 * sp).pow(2)
                updVel(kxx, sp * sin(b), r); updVel(kyy, sp * cos(b), r)
            } else if (sp < GO_SPEED) {
                val r = if (sp < STILL_SPEED) 0.3 * 0.3 else 0.5 * 0.5
                updVel(kxx, 0.0, r); updVel(kyy, 0.0, r)
            } else {
                val cur = hypot(kxx.v, kyy.v)
                if (cur > 0.1) { val k = min(1.0, sp / cur); kxx.v *= k; kyy.v *= k }
            }
        }

        recent.add(Rec(z, w, at, sp)); if (recent.size > 24) recent.removeAt(0)
        // Járműben a megállás azonnal rögzít (lámpa): két Doppler-állás után a pont ott marad, nem csúszkál a következő 5 mp-ben
        if (fix.vehicle == true) {
            if (dopplerOk && sp!! < STILL_SPEED && (fix.acc ?: 99.0) <= 25.0) vehStop++ else vehStop = 0
            if (vehStop >= VEH_STOP_FIXES) {
                say("Jármű: megállt, a pont rögzítve")
                tether = null
                toStill(Vec(kxx.p, kyy.p), max(sigma * sigma, 9.0), at)
                lastAt = at
                return emit(fix, toLL(shown), at, hasSpeed = true, speed = 0.0, hasBearing = true, bearing = lastBearing)
            }
        }
        val longWin = max(if (recent.any { it.speed == null }) NO_SPEED_ENTER_MS.toDouble() else ENTER_MS.toDouble(), 4 * dtS * 1000)
        val wnd = recent.filter { at - it.at <= longWin }
        if (wnd.size >= ENTER_FIXES && at - wnd[0].at >= longWin * 0.8) {
            val slow = wnd.all { it.speed == null || it.speed <= STILL_SPEED + 0.3 }
            val c = geoMedian(wnd.map { WP(it.p, it.w) })
            val rms = robustSpread(wnd.map { it.p }, c)
            val third = max(1, wnd.size / 3)
            val c1 = wmean(wnd.take(third).map { WP(it.p, it.w) }); val c2 = wmean(wnd.takeLast(third).map { WP(it.p, it.w) })
            val net = hypot(c1.x - c2.x, c1.y - c2.y)
            val doppler = wnd.all { it.speed != null }
            if (slow && rms <= (if (doppler) 60 else 45) && (doppler || net <= 6 + 0.5 * rms)) {
                say("Állásba lépett: ${wnd.size} fix, szórás ${f1(rms)} m, ${if (doppler) "Doppler-állás" else "sebességadat nélkül"}; horgony a nyers pontok mediánjára")
                var enter = c; var enterVar = rms * rms; var enterSince = wnd[0].at
                val tt = tether
                if (tt != null && at - tt.leftAt <= TETHER_MAX_MS && !movedFast) {
                    // Visszatérés a bevált horgonyra: ha az új állóhely a testmozgás-bizonyítéknál messzebb van, az elcsúszás GPS-sodródás volt
                    val dBack = hypot(c.x - tt.p.x, c.y - tt.p.y)
                    val ev = max(0.0, bodySec - tt.bodyAtLeave) * WALK_MPS_MAX
                    val slack = max(10.0, fix.acc ?: 10.0)
                    if (dBack > ev + slack && dBack < FREE_JUMP_M) {
                        val t = if (ev < 3.0) 0.0 else min(dBack, ev)
                        enter = Vec(tt.p.x + (c.x - tt.p.x) / dBack * t, tt.p.y + (c.y - tt.p.y) / dBack * t)
                        if (t == 0.0) { enterVar = tt.rms2; enterSince = tt.since }
                        say("Az új állóhely ${f1(dBack)} m-re van a bevált horgonytól, de csak ~${f1(ev)} m testmozgás-bizonyíték volt: GPS-sodródás, vissza a bevált horgonyra (${f1(t)} m)")
                    }
                }
                tether = null
                toStill(enter, enterVar, enterSince)
                lastAt = at
                return emit(fix, toLL(shown), at, hasSpeed = true, speed = 0.0, hasBearing = true, bearing = lastBearing)
            }
        }

        lastAt = at
        val pos = toLL(Vec(kxx.p, kyy.p))
        val spd = hypot(kxx.v, kyy.v)
        val displaySpeed: Double
        if (dopplerOk && sp != null && (fix.acc ?: 999.0) <= WALK_MAX_ACC) {
            displaySpeed = if (sp >= STILL_SPEED) sp else 0.0
        } else {
            val win = recent.takeLast(6)
            var est = 0.0
            if (win.size >= 4) {
                val half = win.size / 2
                val a = win.take(half); val b = win.takeLast(half)
                val ca = wmean(a.map { WP(it.p, it.w) }); val cb = wmean(b.map { WP(it.p, it.w) })
                val ta = a.sumOf { it.at.toDouble() } / a.size; val tb = b.sumOf { it.at.toDouble() } / b.size
                val disp = hypot(cb.x - ca.x, cb.y - ca.y)
                val el = max(0.5, (tb - ta) / 1000)
                val margin = max(2.5, 0.6 * (fix.acc ?: 15.0))
                if (disp >= margin && disp / el >= SPEED_NOISE_FLOOR) est = min(spd, disp / el)
            }
            // Járműben az indulás első fixeinél (még nincs 4 pont a becsléshez) a Kalman-sebesség látszik, nem 0 km/h
            displaySpeed = if (est >= SPEED_NOISE_FLOOR) est else if (fix.vehicle == true && win.size < 4 && spd >= SPEED_NOISE_FLOOR) spd else 0.0
        }
        val bearing = if (displaySpeed >= 0.8) (Math.toDegrees(atan2(kxx.v, kyy.v)) + 360) % 360 else fix.bearing ?: lastBearing
        return emit(fix, pos, at, hasSpeed = true, speed = displaySpeed, hasBearing = true, bearing = bearing)
    }
}
