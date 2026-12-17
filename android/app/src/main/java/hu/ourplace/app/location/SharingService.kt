// ══════════════════════════════════════════════════════════════════════════════
// SharingService.kt — Előtér-szolgáltatás
//
// Amíg megosztunk, navigálunk, lekérték a helyzetünket, vagy lekérhetők vagyunk (csillagozott társ, kikapcsolt megosztás),
// életben tartja a folyamatot lezárt képernyőnél is, és mutatja az állandó értesítést (ki látja épp / navigáció / Leállítás).
// A processzort csak pontos módban (látható app, navigáció, néző) tartja ébren; takarékos módban hagyja aludni.
//
// Részei:
//   • Wakelock és mélyalvás – ébren tartás csak pontos módban; mélyalvásban 1–2 percenkénti könnyű ellenőrzés
//   • Életben tartás – takarékos módban 4 percenkénti rövid ébresztés a relékapcsolat frissítésére
//   • Indítás és parancsok – onStartCommand (leállítás, ellenőrzés, ébresztés), biztonságos előtérbe lépés
//   • Értesítések – az állandó értesítés, a fordulás-értesítés (AOD), a „koppints a folytatáshoz” jelzés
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
import hu.ourplace.app.domain.DEEP_SLEEP_CHECK_MS
import hu.ourplace.app.domain.deepSleepPulseMs
import hu.ourplace.app.domain.KEEPALIVE_MS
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
    /** A processzor ébren tartása (pontos módban). */
    private fun hold() { if (wake?.isHeld != true) wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:sharing").apply { setReferenceCounted(false); acquire() } }
    /** A processzor elengedése (takarékos mód, mélyalvás). */
    private fun letGo() { wake?.takeIf { it.isHeld }?.release() }
    /** A mélyalvás-ellenőrzés ébresztőjének szándéka. */
    private fun pulseIntent() = PendingIntent.getService(this, 3, Intent(this, SharingService::class.java).setAction(ACTION_PULSE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    /** A következő mélyalvás-ellenőrzés ütemezése. */
    private fun schedulePulse(graph: hu.ourplace.app.AppGraph) {
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        // Pontatlan, de mélyalvásban (Doze) is lefutó ébresztés; külön engedély nem kell. Aki nemrég nézett, annál sűrűbb.
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + deepSleepPulseMs(graph.peers.sinceViewerMs()), pulseIntent())
    }
    /** A mélyalvás-ellenőrzés törlése. */
    private fun cancelPulse() { (getSystemService(ALARM_SERVICE) as AlarmManager).cancel(pulseIntent()) }
    // ───────── Életben tartás takarékos módban ─────────
    // Takarékos mód (senki sem néz, nincs navigáció): a CPU alhat; 4 percenként rövid ébresztés frissíti a relékapcsolatokat,
    // hogy egy néző megjelenése (a „hi” a relén) alvás közben is eljusson hozzánk.
    private fun keepAliveIntent() = PendingIntent.getService(this, 4, Intent(this, SharingService::class.java).setAction(ACTION_KEEPALIVE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    /** A következő életben tartó ébresztés ütemezése (4 perc). */
    private fun scheduleKeepAlive() {
        (getSystemService(ALARM_SERVICE) as AlarmManager).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + KEEPALIVE_MS, keepAliveIntent())
    }
    /** Az életben tartó ébresztés törlése. */
    private fun cancelKeepAlive() { (getSystemService(ALARM_SERVICE) as AlarmManager).cancel(keepAliveIntent()) }
    /**
     * A CPU ébren tartása csak pontos módban (látható app, navigáció, néző). Takarékos módban elengedjük (a helyzetfrissítés,
     * a bejövő jelzés és a mozgásérzékelő ébreszt + 4 perces ébresztő); mélyalvásban a ritkább ellenőrző ébresztés fut.
     */
    private fun watchSleep(graph: hu.ourplace.app.AppGraph) {
        if (sleepWatch != null) return
        sleepWatch = scope.launch {
            var wasSleeping = false
            kotlinx.coroutines.flow.combine(graph.engine.deepSleep, graph.engine.awake) { s, a -> s to a }.collect { (sleep, awake) ->
                when {
                    sleep -> { cancelKeepAlive(); schedulePulse(graph); letGo() }
                    awake -> { cancelPulse(); cancelKeepAlive(); hold() }
                    else -> { cancelPulse(); letGo(); scheduleKeepAlive() }
                }
                if (wasSleeping && !sleep) graph.peers.wake()
                wasSleeping = sleep
            }
        }
    }

    // ───────── Indítás és parancsok ─────────
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = (application as OurPlaceApp).graph
        if (intent?.action == ACTION_STOP) {
            graph.navigator.stop(silent = true)
            graph.engine.setSharing(false)
            if (intent.getBooleanExtra(EXTRA_EXIT, false)) graph.exitRequests.tryEmit(Unit)
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        val n = notification(this, graph.navigator.notifText.value, graph.engine.state.value.sharing, graph.navigator.navNotif.value, idle = graph.idleText())
        // Háttérből (újraindítás, frissítés után) a rendszer megtagadhatja a helyes előtérszolgáltatást (pl. nincs „Mindig”
        // helyengedély): ilyenkor nem omlik össze, hanem szól, hogy egy megnyitás kell a folytatáshoz
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(NOTIF_ID, n)
        }.isSuccess
        if (!ok) { notifyNeedsOpen(this); stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_PULSE) {
            // Ébresztés mélyalvásból: először csak könnyű ellenőrzés (pár mp, csak a relén hallgatózik). Ha valaki keres, teljes ébredés
            // (P2P újraépül, „itt vagyok” kimegy, néző esetén pontos módra vált); ha senki, vissza az alvásba.
            if (graph.engine.deepSleep.value) {
                val check = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:check").apply { setReferenceCounted(false); acquire(DEEP_SLEEP_CHECK_MS + 3000) }
                graph.peers.lightCheck(DEEP_SLEEP_CHECK_MS) { found ->
                    graph.engine.noteCheck(found)
                    if (found) {
                        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:pulse").acquire(DEEP_SLEEP_PULSE_AWAKE_MS)
                        graph.engine.pulse()
                    }
                    if (check.isHeld) check.release()
                    if (graph.engine.deepSleep.value) schedulePulse(graph)
                }
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_KEEPALIVE) {
            if (!graph.engine.deepSleep.value && !graph.engine.awake.value) {
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:keepalive").apply { setReferenceCounted(false) }.acquire(8_000)
                graph.peers.keepAlive()
                graph.engine.placeTick()          // kikapcsolt megosztásnál: ritka saját hely-ellenőrzés (otthonról elment-e)
                scheduleKeepAlive()
            }
            return START_STICKY
        }
        if (!graph.engine.deepSleep.value && graph.engine.awake.value) hold()
        watchSleep(graph)
        graph.engine.setPermissionGranted(true)
        return START_STICKY
    }

    override fun onDestroy() { cancelPulse(); cancelKeepAlive(); scope.cancel(); letGo(); wake = null; super.onDestroy() }

    // ───────── Értesítések ─────────
    companion object {
        const val CHANNEL = "sharing"; const val NOTIF_ID = 7; const val ACTION_STOP = "hu.ourplace.STOP"; const val EXTRA_EXIT = "exit"; const val ACTION_PULSE = "hu.ourplace.PULSE"; const val ACTION_KEEPALIVE = "hu.ourplace.KEEPALIVE"

        /** Az állandó értesítés: navigáció közben a következő manőver (távolság + utasítás), különben a megosztás ténye. */
        const val CHANNEL_TURN = "nav_turn"
        const val TURN_ID = 8
        private const val GROUP = "ourplace_nav"

        /**
         * Manőver-jelzés zárt képernyőnél: egy rövid életű, hangtalan, de „új” értesítés a piktogrammal (ugyanazon az
         * azonosítón cserélődik, és a fő értesítéssel egy csoportban van – a panelen egy bejegyzés). Az Always On Display
         * és a zárképernyő az új értesítésre reagál (a folyamatos előtér-értesítésre sok telefon nem). Közben a képernyőt
         * néhány másodpercre felkapcsolja: ha az app előtérben volt lezáráskor, a navigáció látszik a zár felett.
         */
        fun turnAlert(ctx: Context, nn: hu.ourplace.app.location.NavNotif, wakeScreen: Boolean) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notification(ctx, null, false, nn, false)   // a csatornák létrehozása
            val iconId = ctx.resources.getIdentifier("ic_" + nn.icon.replace('-', '_'), "drawable", ctx.packageName).takeIf { it != 0 } ?: R.drawable.ic_stat
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(ctx, CHANNEL_TURN).setSmallIcon(iconId).setLargeIcon(pictogram(ctx, iconId, nn.exit))
                .setContentTitle(nn.title).setContentText(nn.text).setCategory(NotificationCompat.CATEGORY_NAVIGATION)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(false).setSilent(false).setAutoCancel(true).setTimeoutAfter(25_000).setShowWhen(false)
                .setGroup(GROUP).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN).setContentIntent(open).build()
            runCatching { nm.notify(TURN_ID, n) }
            if (wakeScreen) runCatching {
                @Suppress("DEPRECATION")
                val wl = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "OurPlace:turn")
                wl.acquire(8_000)
            }
        }
        fun clearTurnAlert(ctx: Context) { runCatching { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(TURN_ID) } }

        /**
         * Az egyetlen, folyamatosan frissülő értesítés. Navigáció közben: a manőver piktogramja (nagy ikon: irány, körforgalomnál
         * a kijárat száma; kis ikon: az irány nyila az állapotsoron), „táv · teendő” és a részletek. Zárképernyőn teljes tartalommal
         * látszik. [alert]: manőver-bemondás – ilyenkor (ha az app nincs előtérben) a „Navigáció – manőverek” csatornán, hang és
         * rezgés nélkül jelez, így a zárképernyő / Always On Display felvillan vele. Android 16+: „élő értesítésként” kiemelést kér.
         */
        /** A szolgáltatás nem indulhatott el a háttérből: egy koppintás (az app megnyitása) elindítja. */
        fun notifyNeedsOpen(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(android.app.NotificationChannel("resume", "Folytatás", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, hu.ourplace.app.ui.MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            runCatching { nm.notify(9, androidx.core.app.NotificationCompat.Builder(ctx, "resume").setSmallIcon(hu.ourplace.app.R.drawable.ic_stat)
                .setContentTitle("OurPlace: koppints a folytatáshoz").setContentText("A megosztás / lekérhetőség a telefon újraindítása után megnyitásra vár.")
                .setContentIntent(open).setAutoCancel(true).build()) }
        }
        fun notification(ctx: Context, nav: String?, sharing: Boolean, nn: hu.ourplace.app.location.NavNotif? = null, alert: Boolean = false, idle: String? = null): android.app.Notification {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Helymegosztás és navigáció", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            nm.createNotificationChannel(NotificationChannel(CHANNEL_TURN, "Navigáció – manőverek", NotificationManager.IMPORTANCE_HIGH).apply {
                setShowBadge(false); setSound(null, null); enableVibration(false); lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                description = "Kanyar, kijárat, körforgalom előtt felvillan a zárképernyőn / Always On Display-en (hang nélkül; a bemondás a hangszóróból szól)."
            })
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            fun action(label: String, exit: Boolean) = NotificationCompat.Action.Builder(0, label, PendingIntent.getService(ctx, if (exit) 2 else 1,
                Intent(ctx, SharingService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_EXIT, exit), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
            val iconId = nn?.let { ctx.resources.getIdentifier("ic_" + it.icon.replace('-', '_'), "drawable", ctx.packageName) }?.takeIf { it != 0 } ?: R.drawable.ic_stat
            val b = NotificationCompat.Builder(ctx, if (alert && nn != null) CHANNEL_TURN else CHANNEL).setSmallIcon(iconId)
                .setContentTitle(nn?.title ?: if (nav != null) "OurPlace · navigáció" else "OurPlace")
                .setContentText(nn?.text ?: nav ?: if (sharing) "A helyzeted meg van osztva a szobáiddal" else idle ?: "Helymeghatározás")
                .setOngoing(true).setOnlyAlertOnce(!alert).setShowWhen(false).setSilent(!alert)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(if (nav != null || nn != null) NotificationCompat.CATEGORY_NAVIGATION else NotificationCompat.CATEGORY_SERVICE).setContentIntent(open)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(action("Leállítás", false)).addAction(action("Kilépés", true))
                .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            if (nn != null) {
                b.setLargeIcon(pictogram(ctx, iconId, nn.exit)).setPriority(if (alert) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
                // Android 16+ „élő értesítés” (állapotsor-chip, zárképernyő teteje); régebbi rendszeren hatástalan
                b.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
            }
            return b.build()
        }

        /** A manőver piktogramja: zöld lekerekített négyzet, benne az irány; körforgalomnál gyűrű a kijárat számával. */
        private fun pictogram(ctx: Context, iconId: Int, exit: Int): android.graphics.Bitmap {
            val px = (64 * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(96)
            val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            p.color = 0xFF6EDC82.toInt(); c.drawRoundRect(0f, 0f, px.toFloat(), px.toFloat(), px * .28f, px * .28f, p)
            val ink = 0xFF0B1410.toInt()
            if (exit > 0) {
                p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = px * .07f; p.color = ink
                c.drawCircle(px / 2f, px / 2f, px * .32f, p)
                p.style = android.graphics.Paint.Style.FILL; p.textAlign = android.graphics.Paint.Align.CENTER; p.textSize = px * .36f
                p.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
                c.drawText("$exit", px / 2f, px / 2f - (p.descent() + p.ascent()) / 2f, p)
            } else androidx.core.content.ContextCompat.getDrawable(ctx, iconId)?.mutate()?.let { d ->
                d.setTint(ink); val m = (px * .2f).toInt(); d.setBounds(m, m, px - m, px - m); d.draw(c)
            }
            return bmp
        }
    }
}
