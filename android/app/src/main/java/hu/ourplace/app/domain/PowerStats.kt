// ══════════════════════════════════════════════════════════════════════════════
// PowerStats.kt — Energia-napló
//
// Naponta összegzi, mennyi időt töltött az app az egyes energia-módokban, mennyi ideig ment a GPS, tartotta ébren a CPU-t
// (becsült wake lock), navigált, hány helyüzenetet küldött, mekkora volt a hálózati forgalma, mire ment el a rövid háttér-ébrenlét, és mennyit esett az akku. A mérés
// 3 mp-es mintavételű és becslés; készenlétben (kikapcsolt megosztás, háttér) csak a ritka ébresztésekkor jön minta, a köztes idő
// készenlétnek számít. A „nem mért” idő az, amikor a folyamat nem futott (vagy a minták kimaradtak). Tiszta Kotlin, egységtesztelhető.
//
// Részei:
//   • PowerState / powerStateOf / wakeLockHeld
//   • PowerStats (gyűjtő)
//   • powerReportText (a másolható jelentés)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Energia-állapot a naplóban (pontos / takarékos / GPS-szünet / mélyalvás). */
enum class PowerState(val label: String) {
    OFF("Készenlét (nem oszt meg, háttérben)"), LIVE("Élő (néznek / navigáció / képernyő)"), ECO("Takarékos (mozgás, senki sem néz)"),
    PAUSED("GPS szünet (áll, senki sem néz)"), DEEP("Mélyalvás (CPU szabad)"),
}

/** Melyik energia-állapotban vagyunk. */
fun powerStateOf(c: PowerContext, intervalMs: Long, deepSleep: Boolean): PowerState = when {
    deepSleep -> PowerState.DEEP
    !c.sharing && !c.navigating && !c.visible -> PowerState.OFF
    intervalMs == PAUSED_GPS_MS -> PowerState.PAUSED
    precise(c) -> PowerState.LIVE
    else -> PowerState.ECO
}

/** A szolgáltatás wake lockja (SharingService): pontos módban (látható / navigáció / néző) tart, takarékos módban és mélyalvásban nem. */
fun wakeLockHeld(c: PowerContext, deepSleep: Boolean) = precise(c) && !deepSleep

/** Napi energia-napló: idő állapotonként, küldött üzenetek, ellenőrzések, akku. */
class PowerStats {
    private val stateMs = LongArray(PowerState.values().size)
    var gpsMs = 0L; private set
    var wakeMs = 0L; private set
    var navMs = 0L; private set
    var gapMs = 0L; private set
    var sent = 0; private set
    var checks = 0; private set
    var hits = 0; private set
    var batteryFrom: Int? = null; private set
    var batteryTo: Int? = null; private set
    private var lastTick = 0L; private var lastState: PowerState? = null
    /** Hálózati forgalom ma: csomagok és bájtok (le + fel). */
    var packets = 0L; private set
    var bytes = 0L; private set
    private var netPackets = -1L; private var netBytes = -1L

    /** Az app hálózati számlálóinak mostani állása (a telefon indulása óta): a különbség adódik a mai naphoz. */
    fun onNet(totalPackets: Long, totalBytes: Long) {
        if (totalPackets < 0 || totalBytes < 0) return                 // a készülék nem méri
        if (netPackets in 0..totalPackets && netBytes in 0..totalBytes) { packets += totalPackets - netPackets; bytes += totalBytes - netBytes }
        netPackets = totalPackets; netBytes = totalBytes
    }

    /** Rövid háttér-ébrenlétek ma: összesen, okonként (AwakeWhy), végül a relé-megszakadások száma. */
    private val awake = LongArray(AwakeWhy.values().size + 2); private val awakeBase = LongArray(awake.size)
    /** Az ébrenlét-számlálók mostani állása (a folyamat indulása óta): a különbség adódik a mai naphoz. */
    fun onAwake(totals: LongArray) { for (i in awake.indices) { awake[i] += totals[i] - awakeBase[i]; awakeBase[i] = totals[i] } }

    /** Egy mintavétel. Egy minta legfeljebb MAX_TICK_MS-ot számít, a fölötte lévő rész a „nem mért” idő; két készenléti minta közti idő mind készenlét. */
    fun tick(now: Long, state: PowerState, gpsOn: Boolean, wake: Boolean, nav: Boolean, battery: Int?) {
        val raw = if (lastTick == 0L) 0L else (now - lastTick).coerceAtLeast(0L)
        lastTick = now
        val dt = if (state == PowerState.OFF && lastState == PowerState.OFF) raw else minOf(raw, MAX_TICK_MS)
        lastState = state
        gapMs += raw - dt
        stateMs[state.ordinal] += dt
        if (gpsOn) gpsMs += dt
        if (wake) wakeMs += dt
        if (nav) navMs += dt
        if (battery != null) { if (batteryFrom == null) batteryFrom = battery; batteryTo = battery }
    }

    /** Küldött helyüzenet számlálása. */
    fun onSent() { sent++ }
    /** Mélyalvás-ellenőrzés számlálása (találattal). */
    fun onCheck(found: Boolean) { checks++; if (found) hits++ }

    /** Mentéshez. */
    fun toMap(): Map<String, Long> = buildMap {
        PowerState.values().forEach { put("s${it.ordinal}", stateMs[it.ordinal]) }
        put("gps", gpsMs); put("wake", wakeMs); put("nav", navMs); put("gap", gapMs); put("sent", sent.toLong()); put("chk", checks.toLong()); put("hit", hits.toLong())
        put("pkt", packets); put("byt", bytes)
        awake.forEachIndexed { i, v -> put("w$i", v) }
        put("b0", (batteryFrom ?: -1).toLong()); put("b1", (batteryTo ?: -1).toLong())
    }

    /** Visszatöltés mentésből. */
    fun restore(m: Map<String, Long>) {
        PowerState.values().forEach { stateMs[it.ordinal] = m["s${it.ordinal}"] ?: 0L }
        gpsMs = m["gps"] ?: 0L; wakeMs = m["wake"] ?: 0L; navMs = m["nav"] ?: 0L; gapMs = m["gap"] ?: 0L
        sent = (m["sent"] ?: 0L).toInt(); checks = (m["chk"] ?: 0L).toInt(); hits = (m["hit"] ?: 0L).toInt()
        batteryFrom = m["b0"]?.toInt()?.takeIf { it >= 0 }; batteryTo = m["b1"]?.toInt()?.takeIf { it >= 0 }
        packets = m["pkt"] ?: 0L; bytes = m["byt"] ?: 0L
        for (i in awake.indices) awake[i] = m["w$i"] ?: 0L
        lastTick = 0L; lastState = null
    }

    companion object { const val MAX_TICK_MS = 10_000L }
}

/** Időtartam szövegesen (ó / p). */
private fun fmtDur(ms: Long): String {
    val m = ms / 60_000; return if (m >= 60) "${m / 60} ó ${m % 60} p" else "$m p"
}

/** Rövid időtartam szövegesen (egy perc alatt mp-ben). */
private fun fmtShort(ms: Long) = if (ms < 60_000) "${ms / 1000} mp" else fmtDur(ms)

/** Napi jelentés a másoláshoz: napok (legfrissebb elöl), napi összegzés és a módok megoszlása. */
fun powerReportText(days: Map<String, Map<String, Long>>): String {
    if (days.isEmpty()) return "(még nincs adat)"
    return days.keys.sortedDescending().joinToString("\n\n") { d ->
        val m = days.getValue(d)
        val total = PowerState.values().sumOf { m["s${it.ordinal}"] ?: 0L }
        val b0 = m["b0"]?.takeIf { it >= 0 }; val b1 = m["b1"]?.takeIf { it >= 0 }
        buildString {
            append("$d — mért idő: ${fmtDur(total)}")
            val gap = m["gap"] ?: 0L; if (gap > 60_000) append(" (+ ${fmtDur(gap)} nem mért)")
            PowerState.values().forEach { s ->
                val v = m["s${s.ordinal}"] ?: 0L
                if (v > 0) append("\n  ${s.label}: ${fmtDur(v)}" + if (total > 0) " (${v * 100 / total}%)" else "")
            }
            append("\n  GPS: ${fmtDur(m["gps"] ?: 0L)} · wake lock (becsült): ${fmtDur(m["wake"] ?: 0L)} · navigáció: ${fmtDur(m["nav"] ?: 0L)}")
            append("\n  Küldött helyüzenet: ${m["sent"] ?: 0L}")
            val pkt = m["pkt"] ?: 0L
            if (pkt > 0) append("\n  Hálózat: $pkt csomag · ${"%.1f".format((m["byt"] ?: 0L) / 1_048_576.0)} MB" + if (total > 60_000) " (${"%.1f".format(pkt * 60_000.0 / total)} csomag/perc)" else "")
            val aw = m["w0"] ?: 0L
            if (aw > 0) append("\n  Rövid ébrenlét a háttérben: ${fmtShort(aw)} (" + AwakeWhy.values().joinToString(" · ") { "${it.label} ${fmtShort(m["w${it.ordinal + 1}"] ?: 0L)}" } +
                ") · relé-megszakadás: ${m["w${AwakeWhy.values().size + 1}"] ?: 0L}")
            val chk = m["chk"] ?: 0L; val hit = m["hit"] ?: 0L
            if (chk > 0) append("\n  Mélyalvás-ellenőrzés: $chk (találat: $hit) · becsült ébrenlét: ${fmtDur(chk * DEEP_SLEEP_CHECK_MS + hit * DEEP_SLEEP_PULSE_AWAKE_MS)}")
            if (b0 != null && b1 != null) append("\n  Akku: $b0% → $b1%")
        }
    }
}
