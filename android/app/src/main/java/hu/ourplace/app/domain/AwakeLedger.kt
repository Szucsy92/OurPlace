// ══════════════════════════════════════════════════════════════════════════════
// AwakeLedger.kt — Rövid ébrenlétek nyilvántartása
//
// Háttérben a CPU alszik; egy-egy feladathoz (életben tartás, bejövő jelzés, relé újracsatlakozása) rövid ideig ébren kell
// tartani. Minden ok kér egy FELSŐ határt, és amint a dolga kész, elengedi: a telefon addig van ébren, amíg bármelyik oknak kell.
// Közben méri, melyik ok mennyi ébrenlétbe került (energia-napló). Tiszta Kotlin; a valódi zárat a BriefWake adja.
//
// Részei:
//   • AwakeWhy – az ébrenlét okai
//   • AwakeLedger – kérés, elengedés, összesítés
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Miért kell ébren lenni. */
enum class AwakeWhy(val label: String) {
    KEEPALIVE("életben tartás"), SIGNAL("jelzés"), WORK("kérés, kapcsolódás"), RELAY("relé"),
}

/**
 * Az okonkénti határidők és az összesített ébrenlét. [clock]: monoton óra (ms); [apply]: a zár beállítása – ennyi ms-ig kell még
 * ébren lenni (0: elengedhető). Több szálról hívható.
 */
class AwakeLedger(private val clock: () -> Long, private val apply: (Long) -> Unit) {
    private val until = LongArray(AwakeWhy.values().size)
    private val spent = LongArray(AwakeWhy.values().size)
    private var total = 0L; private var last = clock(); private var lost = 0L

    /** Az eltelt ébrenlét elkönyvelése a mostani pillanatig. */
    private fun settle(now: Long) {
        for (i in until.indices) spent[i] += (minOf(now, until[i]) - last).coerceAtLeast(0L)
        total += (minOf(now, until.max()) - last).coerceAtLeast(0L)
        last = now
    }
    /** Ébren tartás legfeljebb [ms] ideig (a korábbi, távolabbi határidő megmarad). */
    @Synchronized fun hold(why: AwakeWhy, ms: Long) {
        val now = clock(); settle(now)
        until[why.ordinal] = maxOf(until[why.ordinal], now + ms)
        apply((until.max() - now).coerceAtLeast(0L))
    }
    /** Az ok dolga kész: már csak [tailMs] ideig kell (a határidőt nem hosszabbítja). */
    @Synchronized fun done(why: AwakeWhy, tailMs: Long = 0L) {
        val now = clock(); settle(now)
        if (until[why.ordinal] <= now) return
        until[why.ordinal] = minOf(until[why.ordinal], now + tailMs)
        apply((until.max() - now).coerceAtLeast(0L))
    }
    /** Megszakadt egy relékapcsolat (csak számlálás). */
    @Synchronized fun relayLost() { lost++ }
    /** Összesítés az indulás óta: teljes ébrenlét (átfedések nélkül), okonként, végül a relé-megszakadások száma. */
    @Synchronized fun totals(): LongArray { settle(clock()); return longArrayOf(total, *spent, lost) }
}
