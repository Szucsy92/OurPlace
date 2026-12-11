// ══════════════════════════════════════════════════════════════════════════════
// SharingService.kt — Előtér-szolgáltatás
//
// Amíg a megosztás be van kapcsolva, lezárt képernyőnél is életben tartja a folyamatot, és mutatja az állandó
// értesítést (Leállítás / Kilépés).
//
// Részei:
//   • onStartCommand – értesítés, előtérbe lépés, wakelock
//   • Mélyalvás – a wakelock elengedése álló, takarékos helyzetben, 5 percenkénti ébresztés (AlarmManager)
//   • onDestroy
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import hu.ourplace.app.domain.DEEP_SLEEP_PULSE_AWAKE_MS
import hu.ourplace.app.domain.DEEP_SLEEP_PULSE_MS
import kotlinx.coroutines.*
import androidx.core.app.NotificationCompat
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.R
import hu.ourplace.app.ui.MainActivity

/**
 * Előtér-szolgáltatás („location” típus): amíg a megosztás vagy a navigáció fut, a folyamat lezárt képernyőnél is él.
 * A tényleges munkát a SharingEngine végzi; a szolgáltatás a folyamatot tartja életben + az állandó értesítést adja.
 */
class SharingService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sleepWatch: Job? = null
    override fun onBind(i: Intent?): IBinder? = null

    // ───────── Wakelock és mélyalvás ─────────
    private val pm get() = getSystemService(POWER_SERVICE) as PowerManager
    private fun hold() { if (wake?.isHeld != true) wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:sharing").apply { setReferenceCounted(false); acquire() } }
    private fun letGo() { wake?.takeIf { it.isHeld }?.release() }
    private fun pulseIntent() = PendingIntent.getService(this, 3, Intent(this, SharingService::class.java).setAction(ACTION_PULSE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun schedulePulse() {
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        // Pontatlan, de mélyalvásban (Doze) is lefutó ébresztés; külön engedély nem kell
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + DEEP_SLEEP_PULSE_MS, pulseIntent())
    }
    private fun cancelPulse() { (getSystemService(ALARM_SERVICE) as AlarmManager).cancel(pulseIntent()) }
    /** A motor mélyalvás-jelzése: igaz → a CPU elengedhető (+ ébresztő); hamis → vissza a wakelock és újracsatlakozás. */
    private fun watchSleep(graph: hu.ourplace.app.AppGraph) {
        if (sleepWatch != null) return
        sleepWatch = scope.launch {
            var was = false
            graph.engine.deepSleep.collect { sleep ->
                if (sleep) { schedulePulse(); letGo() }
                else { cancelPulse(); hold(); if (was) graph.peers.wake() }
                was = sleep
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = (application as OurPlaceApp).graph
        if (intent?.action == ACTION_STOP) {
            graph.navigator.stop(silent = true)
            graph.engine.setSharing(false)
            if (intent.getBooleanExtra(EXTRA_EXIT, false)) graph.exitRequests.tryEmit(Unit)
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        val n = notification(this, graph.navigator.notifText.value, graph.engine.state.value.sharing)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(NOTIF_ID, n)
        if (intent?.action == ACTION_PULSE) {
            // Ébresztés mélyalvásból: rövid ideig ébren (P2P újraépül, „itt vagyok” kimegy, néző esetén pontos módra vált)
            if (graph.engine.deepSleep.value) {
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:pulse").acquire(DEEP_SLEEP_PULSE_AWAKE_MS)
                graph.engine.pulse(); schedulePulse()
            }
            return START_STICKY
        }
        if (!graph.engine.deepSleep.value) hold()
        watchSleep(graph)
        graph.engine.setPermissionGranted(true)
        return START_STICKY
    }

    override fun onDestroy() { cancelPulse(); scope.cancel(); letGo(); wake = null; super.onDestroy() }

    companion object {
        const val CHANNEL = "sharing"; const val NOTIF_ID = 7; const val ACTION_STOP = "hu.ourplace.STOP"; const val EXTRA_EXIT = "exit"; const val ACTION_PULSE = "hu.ourplace.PULSE"

        /** Az állandó értesítés: navigáció közben a következő manőver (távolság + utasítás), különben a megosztás ténye. */
        fun notification(ctx: Context, nav: String?, sharing: Boolean): android.app.Notification {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Helymegosztás és navigáció", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            fun action(label: String, exit: Boolean) = NotificationCompat.Action.Builder(0, label, PendingIntent.getService(ctx, if (exit) 2 else 1,
                Intent(ctx, SharingService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_EXIT, exit), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
            return NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(if (nav != null) "OurPlace · navigáció" else "OurPlace")
                .setContentText(nav ?: if (sharing) "A helyzeted meg van osztva a szobáiddal" else "Helymeghatározás")
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setCategory(if (nav != null) NotificationCompat.CATEGORY_NAVIGATION else NotificationCompat.CATEGORY_SERVICE).setContentIntent(open)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(action("Leállítás", false)).addAction(action("Kilépés", true)).build()
        }
    }
}
