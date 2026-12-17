// ══════════════════════════════════════════════════════════════════════════════
// Transport.kt — Közlekedési mód becslése
//
// Gyalog / bicikli / autó a sebességből, hiszterézissel (az autós mód rövid megállás és araszolás után megmarad, 3 perc állás után gyalogosra áll vissza).
//
// Részei:
//   • TransportMode / TransportState
//   • updateTransport
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Közlekedési mód (gyalog / kerékpár / autó). */
enum class TransportMode(val wire: String) {
    WALK("walk"), BIKE("bike"), CAR("car");
    companion object { fun fromWire(v: Any?): TransportMode? = values().firstOrNull { it.wire == v } }
}
/** A mód-felismerés állapota (jelenlegi, jelölt, mióta jelölt). */
data class TransportState(val mode: TransportMode, val candidate: TransportMode?, val candidateAt: Long)
const val TRANSPORT_HOLD_MS = 7000L
// Három osztály: GYALOG (séta és futás), KERÉKPÁR = köztes (bicikli, roller, e-roller, minden kerekes, erővel hajtott jármű), AUTÓ.
// Átfedés: 8–15 km/h-n fut a futó, megy a roller és a lassú bicikli – itt a lépésjelzés dönt (lépésekkel futás, lépés nélkül kerekes jármű).
/** Lépésekkel még gyalogos (séta, futás, sprint) eddig; efölött a lépésjel hamis (rázkódó jármű), a sebesség dönt. */
private const val STEP_MAX_KMH = 25.0
/** Lépésérzékelővel és lépés nélkül ennél gyorsabban már kerekes jármű (a lassú roller / bicikli kb. 8-tól). */
private const val WHEEL_MIN_KMH = 8.0
/** Lépésérzékelő nélkül a futó és a kerekes sebessége nem választható szét: csak a tartósan 15 km/h feletti számít kerekesnek. */
private const val WHEEL_MIN_NO_SENSOR_KMH = 15.0
/** Hiszterézis: a kerekes mód ennyivel a belépési sebesség alatt is megmarad (nem villog a határon). */
private const val WHEEL_STAY_MARGIN_KMH = 2.0
/** Tartósan ennél gyorsabban, lépés nélkül már autó (az e-roller / e-bike korlátja 25, a gyors bicikli ~30). */
private const val CAR_MIN_KMH = 32.0
private const val WHEEL_HOLD_MS = 10_000L
private const val CAR_ENTER_HOLD_MS = 10_000L
private const val WHEEL_EXIT_HOLD_MS = 15_000L
/** Autóból gyalogosra csak tartós gyalogtempó vált: ennyi sebesség alatt, ennyi ideig. */
private const val CAR_EXIT_KMH = 8.0
private const val CAR_EXIT_HOLD_MS = 15_000L
private const val CAR_EXIT_NO_SENSOR_MS = 60_000L   // lépésérzékelő nélkül hosszabb türelem

/** Ennyi ideje tartó állás után (parkolt, bement a házba) az autós mód gyalogosra áll vissza: álló helyen nincs jármű-piktogram. */
const val PARKED_AFTER_MS = 3 * 60_000L
/** Biciklivel ennyi állás után már gyalogos (a bicikli nem áll sokáig a lámpánál; otthon ne maradjon biciklis a jelzés). */
const val BIKE_PARKED_AFTER_MS = 90_000L
/** Biciklis módban ennyi ideig tartó lassúság / sebességadat nélküliség (pl. bent a házban, ahol a pont nem „áll” stabilan) után gyalogos. */
private const val BIKE_SLOW_EXIT_MS = 120_000L

/**
 * speed: m/s. Becslés, nem járműazonosítás. `walking`: a lépésérzékelő szerint épp lépkedünk-e (null = nincs érzékelő).
 * `stillForMs`: mióta áll a pont (a szűrő „állás” állapota); null = nem áll / nem ismert.
 * Az autós mód rövid megállás és lassú haladás után is megmarad (lámpa, dugó), de:
 *  • [PARKED_AFTER_MS] állás után gyalogosra vált (a jármű parkolt, a személy már a házban van – nincs sebesség, ami leváltaná);
 *  • biciklivel gyorsabban: [BIKE_PARKED_AFTER_MS] állás, [BIKE_SLOW_EXIT_MS] lassúság, vagy lépések után [WHEEL_EXIT_HOLD_MS];
 *  • lassan (< 8 km/h, vagy sebességadat nélkül) járva, lépésekkel [CAR_EXIT_HOLD_MS] után szintén gyalogos.
 * Biciklire autóból soha nem vált.
 */
fun updateTransport(previous: TransportState, speed: Double?, now: Long, manual: TransportMode? = null, walking: Boolean? = null, stillForMs: Long? = null): TransportState {
    if (manual != null) return TransportState(manual, null, now)
    if (stillForMs != null && stillForMs >= PARKED_AFTER_MS && previous.mode != TransportMode.WALK) return TransportState(TransportMode.WALK, null, now)
    val car = previous.mode == TransportMode.CAR
    val bike = previous.mode == TransportMode.BIKE
    if (bike && stillForMs != null && stillForMs >= BIKE_PARKED_AFTER_MS) return TransportState(TransportMode.WALK, null, now)
    if (speed == null || !speed.isFinite() || speed < 0.8) {
        // Járműből kiszállva, bent járkálva nincs használható sebesség: a tartós lépésjelzés önmagában is elég
        if (car && walking == true) return advance(previous, TransportMode.WALK, now, CAR_EXIT_HOLD_MS)
        if (bike) return advance(previous, TransportMode.WALK, now, if (walking == true) WHEEL_EXIT_HOLD_MS else BIKE_SLOW_EXIT_MS)
        return previous.copy(candidate = null, candidateAt = now)
    }
    val kmh = speed * 3.6
    val wheelMin = if (walking == null) WHEEL_MIN_NO_SENSOR_KMH else WHEEL_MIN_KMH
    val target = when {
        // Autóból nem lesz bicikli: csak kiszállás (gyalogtempó, lépésekkel) váltja le
        car -> if (kmh < CAR_EXIT_KMH && walking != false) TransportMode.WALK else TransportMode.CAR
        // Lépésekkel és ésszerű tempóval: séta vagy futás (a rollert / biciklit nem kíséri lépésjel)
        walking == true && kmh <= STEP_MAX_KMH -> TransportMode.WALK
        kmh >= CAR_MIN_KMH -> TransportMode.CAR
        previous.mode == TransportMode.BIKE && kmh >= wheelMin - WHEEL_STAY_MARGIN_KMH -> TransportMode.BIKE
        kmh >= wheelMin -> TransportMode.BIKE
        else -> TransportMode.WALK
    }
    val hold = when {
        car -> if (walking == null) CAR_EXIT_NO_SENSOR_MS else CAR_EXIT_HOLD_MS
        target == TransportMode.CAR -> CAR_ENTER_HOLD_MS
        target == TransportMode.BIKE -> WHEEL_HOLD_MS
        previous.mode == TransportMode.BIKE -> WHEEL_EXIT_HOLD_MS   // kerekesből gyalogosra lassabban: a rázkódó jármű alkalmi hamis lépései ne váltsanak
        else -> TRANSPORT_HOLD_MS
    }
    return advance(previous, target, now, hold)
}

/** Váltás a célmódra, ha a jelölt elég ideig tart. */
private fun advance(previous: TransportState, target: TransportMode, now: Long, hold: Long): TransportState {
    if (target == previous.mode) return previous.copy(candidate = null, candidateAt = now)
    if (target != previous.candidate) return previous.copy(candidate = target, candidateAt = now)
    return if (now - previous.candidateAt >= hold) TransportState(target, null, now) else previous
}
