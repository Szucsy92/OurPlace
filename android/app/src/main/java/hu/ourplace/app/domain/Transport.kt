// ══════════════════════════════════════════════════════════════════════════════
// Transport.kt — Közlekedési mód becslése
//
// Gyalog / bicikli / autó a sebességből, hiszterézissel (az autós szakasz megálláskor sem vált biciklire).
//
// Részei:
//   • TransportMode / TransportState
//   • updateTransport
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

enum class TransportMode(val wire: String) {
    WALK("walk"), BIKE("bike"), CAR("car");
    companion object { fun fromWire(v: Any?): TransportMode? = values().firstOrNull { it.wire == v } }
}
// carAt: az utolsó autós mozgás ideje (az autós szakasz ebből láncolódik, lásd updateTransport)
data class TransportState(val mode: TransportMode, val candidate: TransportMode?, val candidateAt: Long, val carAt: Long = 0)
const val CAR_STICKY_MS = 2 * 60 * 1000L   // autós sebességről ennyi megállással / lassulással sem váltunk biciklire
const val TRANSPORT_HOLD_MS = 7000L

/** speed: m/s. Becslés, nem járműazonosítás. */
fun updateTransport(previous: TransportState, speed: Double?, now: Long, manual: TransportMode? = null): TransportState {
    if (manual != null) return TransportState(manual, null, now)
    if (speed == null || !speed.isFinite() || speed < 0.8) return previous.copy(candidate = null, candidateAt = now)
    val kmh = speed * 3.6
    // Az autós szakasz láncolódik: ≥ 28 km/h, vagy autó módban ≥ 14 km/h, ha az előző autós mozgás óta nem telt el CAR_STICKY_MS (a megállás nem szakítja meg)
    val carChain = kmh >= 28 || (previous.mode == TransportMode.CAR && kmh >= 14 && now - previous.carAt <= CAR_STICKY_MS)
    val p = if (carChain) previous.copy(carAt = now) else previous
    var target = if (kmh >= 28) TransportMode.CAR else if (kmh >= 14) TransportMode.BIKE else TransportMode.WALK
    // Autóból (lassuló / induló forgalomban) nem lesz bicikli; gyalog viszont igen (kiszállás)
    if (target == TransportMode.BIKE && p.mode == TransportMode.CAR && now - p.carAt <= CAR_STICKY_MS) target = TransportMode.CAR
    if (target == p.mode) return p.copy(candidate = null, candidateAt = now)
    if (target != p.candidate) return p.copy(candidate = target, candidateAt = now)
    if (now - p.candidateAt >= TRANSPORT_HOLD_MS) return TransportState(target, null, now, p.carAt)
    return p
}
