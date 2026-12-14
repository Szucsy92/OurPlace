// ══════════════════════════════════════════════════════════════════════════════
// Transport.kt — Közlekedési mód becslése
//
// Gyalog / bicikli / autó a sebességből, hiszterézissel (az autós mód megállás és araszolás után is megmarad).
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
data class TransportState(val mode: TransportMode, val candidate: TransportMode?, val candidateAt: Long)
const val TRANSPORT_HOLD_MS = 7000L
/** Autóból gyalogosra csak tartós gyalogtempó vált: ennyi sebesség alatt, ennyi ideig. */
private const val CAR_EXIT_KMH = 8.0
private const val CAR_EXIT_HOLD_MS = 15_000L
private const val CAR_EXIT_NO_SENSOR_MS = 60_000L   // lépésérzékelő nélkül hosszabb türelem

/**
 * speed: m/s. Becslés, nem járműazonosítás. `walking`: a lépésérzékelő szerint épp lépkedünk-e (null = nincs érzékelő).
 * Az autós mód megmarad megállás és lassú haladás után is; csak kiszállás (gyalogtempó, lépésekkel) váltja le, biciklire soha.
 */
fun updateTransport(previous: TransportState, speed: Double?, now: Long, manual: TransportMode? = null, walking: Boolean? = null): TransportState {
    if (manual != null) return TransportState(manual, null, now)
    if (speed == null || !speed.isFinite() || speed < 0.8) return previous.copy(candidate = null, candidateAt = now)
    val kmh = speed * 3.6
    val car = previous.mode == TransportMode.CAR
    val target = when {
        kmh >= 28 -> TransportMode.CAR
        car -> if (kmh < CAR_EXIT_KMH && walking != false) TransportMode.WALK else TransportMode.CAR
        kmh >= 14 -> TransportMode.BIKE
        else -> TransportMode.WALK
    }
    if (target == previous.mode) return previous.copy(candidate = null, candidateAt = now)
    if (target != previous.candidate) return previous.copy(candidate = target, candidateAt = now)
    val hold = if (!car) TRANSPORT_HOLD_MS else if (walking == null) CAR_EXIT_NO_SENSOR_MS else CAR_EXIT_HOLD_MS
    return if (now - previous.candidateAt >= hold) TransportState(target, null, now) else previous
}
