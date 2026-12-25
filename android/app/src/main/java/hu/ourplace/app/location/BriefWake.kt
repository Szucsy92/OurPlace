// ══════════════════════════════════════════════════════════════════════════════
// BriefWake.kt — Rövid ébrenlét a háttérben
//
// Egyetlen részleges wake lock minden rövid háttérfeladatra; a határidőket és a mérést az AwakeLedger vezeti.
//
// Részei:
//   • BriefWake
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import hu.ourplace.app.domain.AwakeLedger

/** A rövid ébrenlétek közös zára: a [ledger] kéri és engedi el (időkorláttal, így sosem ragad be). */
class BriefWake(ctx: Context) {
    private val lock = (ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:brief").apply { setReferenceCounted(false) }
    val ledger = AwakeLedger({ SystemClock.elapsedRealtime() }) { ms -> runCatching { if (ms > 0) lock.acquire(ms) else if (lock.isHeld) lock.release() } }
}
