// ══════════════════════════════════════════════════════════════════════════════
// BackgroundUpdate.kt — Háttérfrissítés
//
// Az app érintés nélkül frissíti magát: a rendszer ütemezője (JobScheduler) 6 óránként – és bezárás után, ha vár egy
// frissítés, fél percen belül – elindítja a háttérfrissítést (AppGraph.backgroundUpdate): keresés, letöltés bármilyen
// hálózaton, majd csendes telepítés, de csak amikor nem zavar (nincs előtérben, nincs navigáció, senki sem néz).
// A telepítés eredménye a vevőhöz érkezik; ha a rendszer megerősítést kérne, arra a verzióra a szokásos ablak jön.
//
// Részei:
//   • UpdateJobs – ütemezés: rendszeres (6 óránként) és hamarosan (bezárás után / újrapróbálás)
//   • UpdateJobService – a feladat futtatása (legfeljebb néhány percig)
//   • UpdateResultReceiver – a csendes telepítés eredménye
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// ───────── Ütemezés ─────────

/** A háttérfrissítés ütemezése a rendszer feladatütemezőjével (Doze-barát, újraindítás után is megmarad). */
object UpdateJobs {
    /** Rendszeres ellenőrzés azonosítója. */
    private const val PERIODIC_ID = 4201
    /** Egyszeri, hamarosan futó ellenőrzés azonosítója (bezárás után / újrapróbálás). */
    private const val SOON_ID = 4202
    /** Rendszeres ellenőrzés: 6 óránként (2 órás rugalmassággal, hogy a rendszer más ébredéssel összevonhassa). */
    private const val PERIOD_MS = 6 * 3600_000L
    private const val FLEX_MS = 2 * 3600_000L

    /** A feladatütemező. */
    private fun js(ctx: Context) = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    /** Rendszeres ellenőrzés beállítása – csak ha még nincs (az újraütemezés a számlálót is újraindítaná). */
    fun schedulePeriodic(ctx: Context) = runCatching {
        if (js(ctx).getPendingJob(PERIODIC_ID) != null) return@runCatching
        js(ctx).schedule(JobInfo.Builder(PERIODIC_ID, ComponentName(ctx, UpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)          // mobilneten és Wi-Fin is
            .setPeriodic(PERIOD_MS, FLEX_MS)
            .setPersisted(true)
            .build())
    }

    /** Egyszeri ellenőrzés [delayMs] múlva (a korábbi egyszerit felülírja). */
    fun scheduleSoon(ctx: Context, delayMs: Long) = runCatching {
        js(ctx).schedule(JobInfo.Builder(SOON_ID, ComponentName(ctx, UpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(delayMs)
            .setPersisted(true)
            .build())
    }
}

// ───────── A feladat ─────────

/** Háttérfrissítés futtatása: keresés, letöltés, csendes telepítés (ha épp nem zavar); különben 20 perc múlva újra. */
class UpdateJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** Indul a feladat: a munka a háttérben fut, a végén jelezzük a rendszernek. */
    override fun onStartJob(params: JobParameters): Boolean {
        val g = (applicationContext as? hu.ourplace.app.OurPlaceApp)?.graph ?: return false
        job = scope.launch {
            val retry = runCatching { g.backgroundUpdate() }.getOrDefault(true)
            if (retry) UpdateJobs.scheduleSoon(applicationContext, RETRY_MS)
            jobFinished(params, false)
        }
        return true
    }

    /** A rendszer leállítja (pl. elment a hálózat): a letöltés a következő futáskor folytatódik. */
    override fun onStopJob(params: JobParameters): Boolean { job?.cancel(); return true }

    companion object {
        /** Újrapróbálás, ha épp nem lehetett telepíteni (használod, navigálsz, néznek) vagy a letöltés megszakadt. */
        const val RETRY_MS = 20 * 60_000L
    }
}

// ───────── A telepítés eredménye ─────────

/** A csendes telepítés eredménye (PackageInstaller): megerősítést kért / sikertelen / sikeres. */
class UpdateResultReceiver : BroadcastReceiver() {
    /** Az eredmény átadása a gráfnak (napló, tartalék a szokásos ablakra). */
    override fun onReceive(context: Context, intent: Intent) {
        val g = (context.applicationContext as? hu.ourplace.app.OurPlaceApp)?.graph ?: return
        g.onSilentResult(
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
            intent.getLongExtra(EXTRA_CODE, 0L),
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
            intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
        )
    }

    companion object {
        /** A vevő saját művelete (explicit intent, csak a rendszer telepítője hívja vissza). */
        const val ACTION = "hu.ourplace.app.UPDATE_RESULT"
        /** A telepített verziószám az intentben. */
        const val EXTRA_CODE = "code"
    }
}
