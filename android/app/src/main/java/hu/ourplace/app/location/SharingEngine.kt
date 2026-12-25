// ══════════════════════════════════════════════════════════════════════════════
// SharingEngine.kt — A saját helyzet motorja
//
// Nyers fix → drift-szűrő → saját helyek → Wi-Fi-rögzítés → megjelenítés és (megosztásnál) küldés, energia-
// ütemezéssel. Az alkalmazás szintjén él.
//
// Részei:
//   • SelfState / WifiStatus – a felület állapota
//   • Szűrő, mérés-rögzítés
//   • Érzékelők és környezeti jelek
//   • Tartózkodások (bármely helyen érkezés / indulás, mentett helyen névvel), és ritka ellenőrzésük, amikor a követés nem fut; minden mérés a saját naplóba is (JournalRecorder)
//     (Wi-Fi-váltás, 30 percenként)
//   • Wi-Fi-felismerés
//   • Energia-mód: pontos (látható / navigáció / néző) vagy takarékos (ritkított, állva szünetelő GPS)
//   • Irány (iránytű / GPS)
//   • Vezérlés: engedély, láthatóság, megosztás, navigáció, közlekedés
//   • Lekérés – csillagozott társ kéri kikapcsolt megosztás mellett: csak neki, csak amíg néz
//   • Lekérés a naplóból – tartózkodásnál bizonyítékkal (friss ott mérés / ugyanaz a Wi-Fi) a csomag GPS nélkül megy; különben
//     egy pont dönt (mozgásjel után műholdas); amíg néz, kétpercenként újra (watchStay); úton élő mód, amíg néz és meg nem érkezünk
//   • Készenléti mozgásjel – jelentős-mozgás érzékelő, amikor a követés nem fut (bizonyíték, és gyors indulás-ellenőrzés)
//   • Elindulás-felismerés – a saját telefon ismeri fel, és „elindult” jelzést küld (helyzet nélkül)
//   • Követés indítása / leállítása (takarékos módban kötegelt GPS)
//   • onFix – egy fix teljes feldolgozása; küldés csak nézőnek, a legutóbbi helyzet mindig frissen tartva
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.content.Context
import hu.ourplace.app.data.MeasureRecorder
import hu.ourplace.app.data.Prefs
import hu.ourplace.app.data.Store
import hu.ourplace.app.domain.*
import hu.ourplace.app.p2p.PeerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

// ───────── A felület állapota ─────────
data class SelfState(
    val point: LatLng? = null, val rawPoint: LatLng? = null, val acc: Double? = null, val speed: Double? = null,
    val heading: Double? = null, val at: Long? = null, val still: Boolean = false, val stoppedSince: Long? = null, val place: PlaceVisit? = null,
    /** Tartózkodás (Visits.kt): a mostani (bármely helyen, legalább 5 perce) és az előző (honnan, mettől meddig). */
    val stay: StayInfo? = null, val prevStay: StayInfo? = null,
    val transport: TransportMode = TransportMode.WALK, val manualTransport: TransportMode? = null,
    val sharing: Boolean = false, val sharingSince: Long? = null, val battery: Int? = null,
    val tracking: Boolean = false, val error: String? = null, val gpsIntervalMs: Long = ACTIVE_GPS_MS,
    val placeShiftM: Double = 0.0,
    /** Érzékelők: fizikailag mozdulatlan-e a telefon, és milyen hálózaton van (Wi-Fi / mobiladat). */
    val physicallyStill: Boolean = false, val net: NetKind = NetKind.NONE, val metered: Boolean = false,
    val hasStepSensor: Boolean = false,
    /** A Wi-Fi felismert egy saját helyet, és a pont annak kijelölt pontján áll (a GPS helyett). */
    val wifiSnapped: Boolean = false,
    /** Kikapcsolt megosztás mellett épp lekérte a helyzetünket (csillagozott társak eszközazonosítói): csak ők kapják, amíg néznek. */
    val pulledBy: Set<String> = emptySet(),
) {
    /** Megy-e most a helyzetünk valakihez (bekapcsolt megosztás vagy lekérés). */
    val live: Boolean get() = sharing || pulledBy.isNotEmpty()
}

/** A legutóbbi Wi-Fi-felmérés és a felismerés állapota (a Saját helyek panelnek). */
data class WifiStatus(val scan: Map<String, Int> = emptyMap(), val at: Long = 0, val hit: WifiHit? = null, val bestScore: Double = 0.0)

// ───────── SharingEngine ─────────
/**
 * A saját helyzet teljes folyamata: nyers fix → drift-szűrő → saját helyek korrekciója → megjelenítés és (megosztásnál) küldés.
 * Az alkalmazás szintjén él (nem az Activity-n), így a megosztás zárolt képernyőnél is fut, amíg az előtér-szolgáltatás tartja a folyamatot.
 */
class SharingEngine(
    private val ctx: Context, private val store: Store, private val location: LocationSource, private val peers: () -> PeerManager,
    /** Mérés rögzítése (visszajátszáshoz); a szűrő minden bemenete és új indulása ide is kerül, amíg aktív. */
    val measure: MeasureRecorder,
    /** A saját napló (JournalRecorder.kt): minden helymérés ide is kerül (tartózkodások, utak). */
    val journal: hu.ourplace.app.data.JournalRecorder,
    /** A rövid háttér-ébrenlétek mérése (az energia-naplóhoz). */
    private val briefWake: hu.ourplace.app.domain.AwakeLedger,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(SelfState())
    val state: StateFlow<SelfState> = _state.asStateFlow()
    /** A saját nyomvonal az engine-ben épül (nem a UI-ban): a UI háttérben nem rekomponálódik, így ott a pontok kimaradtak és visszatéréskor egyenes vonal húzódott. */
    private val _track = MutableStateFlow<List<TrackPoint>>(emptyList())
    val track: StateFlow<List<TrackPoint>> = _track.asStateFlow()
    /** A saját nyomvonal törlése. */
    fun clearTrack() { _track.value = clearTrackHistory(_track.value) }
    /** Az utolsó mentett saját hely: csak a kezdő kamerához kell (nem jelölő és nem nyomvonal-pont). */
    val lastKnown: LatLng? = store.loadLastPos()
    private var lastSavedAt = 0L
    val recentFixes = ArrayDeque<FixLite>()

    // ───────── Szűrő és mérés-rögzítés ─────────
    /** Új szűrő: az előző futás horgonyát csak tippként kapja (a döntés a friss mérésekből történik, lásd DriftFilter.seedAnchor). */
    private fun newFilter() = DriftFilter().also { f ->
        val a = store.loadAnchor()
        a?.let { (p, at) -> f.seedAnchor(p.lat, p.lng, at) }
        measure.onReset(System.currentTimeMillis(), a?.first, a?.second)
    }

    /** Mérés indítása: új szűrő indul (a horgony-tippel), így a felvétel elejétől pontosan visszajátszható. */
    fun startMeasure(appVersion: String): Boolean {
        if (!measure.start(appVersion)) return false
        measure.onPlaces(System.currentTimeMillis(), places)
        filter = newFilter(); recentFixes.clear()
        return true
    }
    /** A mérés-rögzítés leállítása. */
    fun stopMeasure() = measure.stop()
    private var filter = newFilter()
    private var savedAnchor: LatLng? = null; private var savedAnchorAt = 0L
    private var job: Job? = null
    private var visible = false; private var granted = false
    private var stepping = false; private var compass: Double? = null
    private var headingState = HeadingState(HeadingSource.GPS, null)
    /**
     * Valódi menetirány (GPS-ből), csak mozgás közben (≥ 3 m/s). Az iránytű a telefon tájolását méri, nem a haladási
     * irányt (tartóban, zsebben más) – útvonal-újratervezéshez ezért csak a GPS-irány jó; ha nincs, null.
     */
    fun travelCourse(): Double? = headingState.angle?.takeIf { headingState.source == HeadingSource.GPS && (_state.value.speed ?: 0.0) >= 3.0 }
    private var transportState = TransportState(TransportMode.WALK, null, 0)
    /** Mikor választottuk kézzel a közlekedési módot. */
    private var manualAt = 0L
    /** Az érvényes közlekedési mód: a kézi, amíg él, különben a felismert. */
    private fun mode() = _state.value.manualTransport ?: transportState.mode
    /** A mód-felismerés egy lépése; a lejárt kézi választást feloldja. */
    private fun stepMode(speed: Double?, now: Long, walking: Boolean?, stillForMs: Long?) {
        val manual = _state.value.manualTransport
        val (auto, keep) = stepTransport(transportState, manual, manualAt, speed, now, walking, stillForMs)
        transportState = auto
        if (keep != manual) logNote("közlekedés: a kézi választás feloldva (az út véget ért)")
        if (keep != manual || _state.value.transport != (keep ?: auto.mode)) _state.update { it.copy(manualTransport = keep, transport = keep ?: auto.mode) }
    }
    /** Hosszú mérés nélküli idő után (az app zárva volt) a korábbi jármű már nem érvényes: gyalogosról indulunk, autóban 10 mp alatt visszavált. */
    private fun dropStaleMode(now: Long) {
        if (navigating || now - maxOf(lastFixAt, manualAt) < TRANSPORT_STALE_MS || mode() == TransportMode.WALK && _state.value.manualTransport == null) return
        transportState = TransportState(TransportMode.WALK, null, now)
        _state.update { it.copy(manualTransport = null, transport = TransportMode.WALK) }
    }
    private var lastLive: LocationMessage? = null
    private var lastSent = 0L; private var curInterval = ACTIVE_GPS_MS
    private var places: List<Place> = store.loadPlaces()
    private var anchorForWake: LatLng? = null
    private var visits: StayState? = store.loadStays()
    private var visitsSaved: StayState? = visits
    /**
     * Hol tartózkodunk (Visits.kt): bármely helyen érkezés / indulás, mentett helyen a nevével (Wi-Fi vagy távolság szerint).
     * [leftHint] / [arriveHint]: a Wi-Fi elvesztése / visszatérése (ritka mérésnél ezekből az időpontok).
     */
    private fun trackPlace(p: LatLng, wifiPlaceId: String?, now: Long, acc: Double?, leftHint: Long = 0L, arriveHint: Long = 0L,
                           mode: TransportMode? = null): StayState? {
        val gapFrom = visits?.lastObs
        notePoint(p, acc, now)
        if ((acc ?: 0.0) <= VISIT_MAX_ACC_M) lastMeasuredAt = maxOf(lastMeasuredAt, now)
        val v = updateVisits(visits, places, p, acc, now, wifiPlaceId, leftHint, arriveHint)
        visits = v
        if (v != null && v.confirmed && v.outsideSince == null && v.lastNear == now) measuredNearAt = maxOf(measuredNearAt, now)
        if (v != null) {
            val old = visitsSaved
            // Mentés: ha változott a (megerősített) tartózkodás, vagy percenként (az utolsó ott mért idő miatt). Úton a jelölt hely
            // minden méréssel odébb lép: az nem ok a mentésre (korábban másodpercenként írt).
            if (old == null || old.confirmed != v.confirmed || (v.confirmed && old.since != v.since) || old.prev != v.prev || old.placeId != v.placeId || v.lastObs - old.lastObs >= 60_000) {
                store.saveStays(v); visitsSaved = v
            }
            journal.observe(v, gapFrom, p, acc, mode, now)
        }
        return v
    }

    // ───────── Saját hely ellenőrzése, amikor a követés nem fut ─────────
    // Kikapcsolt megosztásnál (készenlétben) nincs helymérés: nem látnánk, hogy elmentünk, hová érkeztünk, és visszaérve azt
    // hinnénk, végig ott voltunk („Otthon: tegnap 17:17 óta”). Ezért ilyenkor egy-egy pontot kérünk: a Wi-Fi elvesztése után 4
    // (ha kell, 8) perccel műholdasan, visszatérésekor 20 mp múlva műholdasan, és 30 percenként energiatakarékosan (Wi-Fi / cella).
    // Az indulás ideje a Wi-Fi elvesztése, az érkezésé a visszatérése, ha a két mérés közé esik; különben becsült („~”). Éjszakai
    // Wi-Fi-kiesés nem számít indulásnak: a pont ilyenkor bent van, a tartózkodás folytatódik. Bármely helyre érvényes (Visits.kt).
    private var lostSince = 0L; private var lastLossStart = 0L; private var lossTries = 2
    private var wifiBackAt = 0L; private var backChecked = true
    private var lastPlaceCheck = 0L; private var placeChecking = false
    /** Az utolsó valódi (mért) helymeghatározás ideje: bizonyíték mellett is legalább ennyi időnként mérünk (biztonsági háló). */
    private var lastMeasuredAt = 0L
    /** Az utolsó valódi (mért) pont ideje, amely a megerősített tartózkodás helyén volt; a mérés nélküli bizonyítékok ehhez mérnek. */
    private var measuredNearAt = 0L
    /** A mostani Wi-Fi-kapcsolat (hálózatonként azonosítva) mióta tart megszakítás nélkül; 0 = nem Wi-Fi-n vagyunk / nem tudjuk. */
    private var wifiSince = 0L; private var wifiNet = 0L
    /**
     * Hálózatváltás (AppGraph): Wi-Fi-n vagyunk-e most, és melyik hálózaton ([net]: a hálózat azonosítója). Másik Wi-Fi-re váltás
     * (pl. az autó hotspotja) is megszakításnak számít: az „ugyanazon a Wi-Fi-n maradt” bizonyíték csak ugyanarra a hálózatra él.
     */
    fun onNetwork(onWifi: Boolean, net: Long = 0L) {
        val now = System.currentTimeMillis()
        if (onWifi) { if (wifiSince == 0L || net != wifiNet) { wifiSince = now; wifiNet = net } } else { wifiSince = 0L; wifiNet = 0L }
        if (!onWifi && lostSince == 0L) { lostSince = now; lastLossStart = now; lossTries = 0 }
        if (onWifi && lostSince != 0L) { if (now - lostSince >= 60_000L) { wifiBackAt = now; backChecked = false }; lostSince = 0L }
        placeTick(now)
    }
    /**
     * Ritka helyellenőrzés (4 percenkénti ébresztéskor és hálózatváltáskor); követés közben nem kell, a fixek úgyis jönnek.
     * Wi-Fi elvesztése után 4 (ha kell, 8) perccel és visszatérése után 20 mp-cel előbb műholdas pont; jelentős mozgás után
     * 3 perccel, kint (indulás még nem biztos) 2, úton / új helyen 6 perccel, és félóránként olcsó (Wi-Fi / cella). A félórás
     * ellenőrzés elmarad, ha a jelenlét bizonyított (ugyanazon a Wi-Fi-n maradt / nem mozdult): ilyenkor a tartózkodás mérés
     * nélkül is most ott mértnek számít.
     */
    fun placeTick(now: Long = System.currentTimeMillis()) {
        if (job?.isActive != true) recordPower(now)          // készenlétben ez az energia-napló mintája
        if (job?.isActive == true || placeChecking || !granted) return
        val high = when {
            lostSince != 0L && lossTries < 2 && now - lostSince >= 4 * 60_000L * (lossTries + 1) -> { lossTries++; true }
            !backChecked && now - wifiBackAt >= 20_000L -> { backChecked = true; true }
            quickCheckAt != 0L && now >= quickCheckAt -> { quickCheckAt = 0L; false }
            now - lastPlaceCheck >= 30 * 60_000L -> false
            else -> return
        }
        lastPlaceCheck = now
        // Biztonsági háló: bizonyíték mellett is mérünk néha (Wi-Fi-vel 4, csak mozgásjellel 2 óránként), ha az érzékelő tévedne.
        // A Wi-Fi elvesztése / visszatérése utáni műholdas ellenőrzés is elmarad, ha a telefon azóta nem mozdult (pl. éjjel
        // újraindult a router): mozdulatlan telefonnal nem lehet elmenni.
        val safetyDue = now - lastMeasuredAt >= (if (wifiVerified()) 4 else 2) * 3_600_000L
        if ((!high || quietVerified()) && !safetyDue && confirmPresence(now) != null) {
            logNote("helyellenőrzés: mérés nélkül – ${when { now - measuredNearAt <= PRESENT_FRESH_MS -> "épp most mértük"; wifiVerified() -> "ugyanazon a Wi-Fi-n"; else -> "nem mozdult" }}"); return
        }
        placeChecking = true
        val wl = (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:place").apply { setReferenceCounted(false); acquire(60_000L) }
        scope.launch(Dispatchers.Main) {
            try {
                val f = locate(high) ?: return@launch
                if (job?.isActive == true) return@launch            // közben indult követés: az dönt
                val t = minOf(f.at ?: System.currentTimeMillis(), System.currentTimeMillis())
                // Az indulás / érkezés ideje a Wi-Fi elvesztése (vagy az első mozgásjel) / visszatérése, ha a két mérés közé esik (Visits.kt dönt)
                val vs = trackPlace(LatLng(f.lat, f.lng), wifiMatcher.active(t)?.placeId, t, f.acc, leftHint = departHint(), arriveHint = wifiBackAt)
                _state.update { it.copy(place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev) }
                // Épp kint (az indulás még nem biztos) vagy úton / új helyen: hamar újra nézünk (2 / 6 perc), hogy az indulás és az
                // érkezés ne csak a következő félórás ellenőrzéskor derüljön ki
                if (vs != null && quickCheckAt == 0L && (vs.outsideSince != null || !vs.confirmed)) quickCheckAt = t + (if (vs.outsideSince != null) 2 else 6) * 60_000L
                logNote("helyellenőrzés (${if (high) "műholdas" else "takarékos"}, ±${f.acc?.toInt() ?: "?"} m): ${vs?.current()?.let { (it.name ?: "itt") + " – tartózkodás" } ?: if (vs?.confirmed == false) "úton / új helyen" else "–"}")
            } finally { placeChecking = false; if (wl.isHeld) wl.release() }
        }
    }
    /**
     * Egyetlen pont a lehető legolcsóbban: [high] = előbb műholdas (úton, indulás-ellenőrzés), különben előbb Wi-Fi / cella;
     * ha az első nem elég pontos (vagy nincs), a másik. A kettő közül a pontosabb (legfeljebb 150 m-es) számít.
     */
    private suspend fun locate(high: Boolean): RawFix? {
        val first = location.single(high, if (high) 25_000L else 15_000L)
        if (first != null && (first.acc ?: 999.0) <= (if (high) 50.0 else 80.0)) return first
        val second = location.single(!high, if (high) 15_000L else 25_000L)
        return listOfNotNull(first, second).filter { (it.acc ?: 999.0) <= VISIT_MAX_ACC_M }.minByOrNull { it.acc ?: 999.0 }
    }
    /** Az indulás valószínű ideje ritka mérésnél: a Wi-Fi elvesztése, ha az az utolsó ott mérés után volt; különben az első mozgásjel. */
    private fun departHint(): Long {
        val near = visits?.lastNear ?: 0L
        return if (lastLossStart > near) lastLossStart else motionRunStart
    }
    private var physicallyStill = false; private var envWakeUntil = 0L
    private var stepsAllowed = false
    // ───────── Érzékelők és környezeti jelek ─────────
    private val sensors = DeviceSensors(ctx, object : SensorListenerOut {
        override fun onHeading(trueHeading: Double) { compass = trueHeading; updateLiveHeading(trueHeading) }
        override fun onWalking(walking: Boolean) { stepping = walking; if (walking) wakeIfPaused() }
        override fun onStep(at: Long) { wakeIfPaused() }
        override fun onPhysicallyStill(still: Boolean) { physicallyStill = still; _state.update { it.copy(physicallyStill = still) }; if (!still) wakeIfPaused() }
        override fun onSignificantMotion() { motionWake() }
        override fun onBattery(percent: Int?) { _state.update { it.copy(battery = percent) } }
        override fun onCharging(on: Boolean) { charging = on }
    })
    private val env = EnvironmentSignals(ctx, { kind, metered, regained ->
        _state.update { it.copy(net = kind, metered = metered) }
        if (regained) peers().wake()          // Wi-Fi ↔ mobiladat váltás: újracsatlakozás + újraközlés
    }, { motionWake() }, store.wifiSalt(), { scan -> onWifiScan(scan) })

    // ── Saját helyek Wi-Fi-felismerése ──
    private val wifiMatcher = WifiMatcher()
    private val _wifi = MutableStateFlow(WifiStatus())
    val wifi: StateFlow<WifiStatus> = _wifi.asStateFlow()
    /** Friss (legfeljebb 2 perces) felmérés a tanításhoz; null, ha nincs. */
    fun freshWifiScan(now: Long = System.currentTimeMillis()): Map<String, Int>? = _wifi.value.takeIf { now - it.at < 120_000 && it.scan.isNotEmpty() }?.scan
    /** Wi-Fi-keresés eredménye: helyfelismerés, rögzítés a hely pontjára. */
    private fun onWifiScan(scan: Map<String, Int>) {
        val now = System.currentTimeMillis()
        val hit = wifiMatcher.update(places, scan, now)
        _wifi.value = WifiStatus(scan, now, hit, wifiMatcher.bestScore)
        measure.onWifiScan(now, scan, hit, wifiMatcher.bestScore)
    }

    /** Mozgásra utaló, GPS-től független jel (jelentős mozgás, Wi-Fi/cella/Bluetooth-környezet változás).
     *  Pontos módban ritkított mérésből azonnal 1 mp; takarékos módban a szüneteltetett GPS 10 mp-es méréssel újraindul
     *  (vezetés közben a cellaváltás folyamatos – attól nem kapcsolunk 1 mp-re, ha senki sem néz). */
    private fun motionWake() {
        envWakeUntil = System.currentTimeMillis() + 60_000
        if (!shouldTrack()) return
        val target = if (precise(powerContext())) ACTIVE_GPS_MS else ECO_GPS_MS
        if (curInterval > target) restartWithInterval(target)
    }
    /**
     * Lépés, járás vagy a mozdulatlanság vége: a szüneteltetett GPS-t, és pontos módban az állva ritkított (3 mp-es) GPS-t is azonnal
     * 1 mp-re ébreszti – az első mozdulattól nem marad le a jelölő (máskor a fixek úgyis jönnek).
     */
    private fun wakeIfPaused() { if (curInterval == PAUSED_GPS_MS || (curInterval > ACTIVE_GPS_MS && precise(powerContext()))) motionWake() }

    // ───────── Mélyalvás (a CPU is alhat; a SharingService engedi el / veszi vissza a wake lockot) ─────────
    /** Beállítás: „Mélyalvás álló helyzetben” (alapból ki; 30% alatt töltés nélkül magától is él). */
    @Volatile var deepSleepPref = store.loadPrefs().deepSleep
    private var charging = false
    private var pausedSince = 0L
    private val _deepSleep = MutableStateFlow(false)
    /** Igaz: a CPU elengedhető, a P2P-kapcsolat ilyenkor megszakadhat; mozgásra vagy 5 percenkénti ébresztéskor áll helyre. */
    val deepSleep: StateFlow<Boolean> = _deepSleep.asStateFlow()
    private val _awake = MutableStateFlow(false)
    /**
     * Igaz: a szolgáltatás tartsa ébren a CPU-t (pontos mód: látható app, navigáció vagy néző). Hamis: a CPU alhat – a helyzet-
     * frissítés, a bejövő jelzés és a mozgásérzékelő ébreszti, a relékapcsolatot 4 percenkénti ébresztő tartja frissen.
     */
    val awake: StateFlow<Boolean> = _awake.asStateFlow()
    // ───────── Energia-napló (PowerStats.kt) ─────────
    private val powerStats = PowerStats()
    private var powerDay = ""; private var powerSavedAt = 0L
    /** Energia-napló: az eltelt idő hozzáírása az aktuális állapothoz (pontos / takarékos / szünet / mélyalvás). */
    private fun recordPower(now: Long) {
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(now))
        if (powerDay.isEmpty()) { powerDay = day; store.loadPowerDays()[day]?.let { powerStats.restore(it) } }
        else if (day != powerDay) { store.savePowerDay(powerDay, powerStats.toMap()); powerStats.restore(emptyMap()); powerDay = day }
        val c = powerContext(); val ds = _deepSleep.value
        powerStats.tick(now, powerStateOf(c, curInterval, ds), curInterval != PAUSED_GPS_MS && !ds && (c.sharing || c.navigating || c.visible),
            wakeLockHeld(c, ds), c.navigating, if (job?.isActive == true) _state.value.battery else batteryNow()?.toInt())
        val uid = android.os.Process.myUid()
        powerStats.onNet(android.net.TrafficStats.getUidRxPackets(uid) + android.net.TrafficStats.getUidTxPackets(uid),
            android.net.TrafficStats.getUidRxBytes(uid) + android.net.TrafficStats.getUidTxBytes(uid))
        powerStats.onAwake(briefWake.totals())
        if (now - powerSavedAt > 60_000) { powerSavedAt = now; store.savePowerDay(powerDay, powerStats.toMap()) }
    }
    /** Egy sor a (másolható) napló végére: pl. a traffipax-jelzések időpontjai. */
    fun logNote(text: String) {
        filterLog.addLast("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())} $text")
        while (filterLog.size > 300) filterLog.removeFirst()
    }
    /** Egy mélyalvás-ellenőrzés eredménye (a jelentéshez). */
    fun noteCheck(found: Boolean) { powerStats.onCheck(found) }
    /** A másolható energia-jelentés (a mai nap és az előző napok). */
    fun powerReport(): String { recordPower(System.currentTimeMillis()); store.savePowerDay(powerDay, powerStats.toMap()); return powerReportText(store.loadPowerDays()) }

    /** Mélyalvás be- / kikapcsolása (álló, takarékos helyzetben, beállítás vagy alacsony akku szerint). */
    private fun updateDeepSleep(now: Long = System.currentTimeMillis()) {
        val paused = curInterval == PAUSED_GPS_MS && pausedSince > 0 && job?.isActive == true
        val ok = paused && deepSleepAllowed(now - pausedSince, precise(powerContext()), deepSleepPref, _state.value.battery, charging)
        if (_deepSleep.value != ok) _deepSleep.value = ok
    }
    /** Ébresztés mélyalvásból (5 percenként): a következő „itt vagyok” azonnal menjen ki, a kapcsolatok épüljenek újra. */
    fun pulse() { lastSent = 0; peers().wake() }

    // ───────── Energia-mód (pontos / takarékos) ─────────
    /** Az utolsó fix szerint tartósan áll-e (a GPS szüneteltetéséhez és a ritkításhoz). */
    private var lastCalm = false
    /** A „néznek” csak akkor számít, ha megy is valakihez a helyzetünk: kikapcsolt megosztásnál a nézés nem ébreszt (nincs mit küldeni). */
    private fun powerContext() = PowerContext(visible, _state.value.live, peers().watched.value && _state.value.live, lastCalm, navigating)
    /** Érzékelők, környezetfelmérés és a szívverés igazítása a módhoz. */
    private fun applyPowerMode() {
        val c = powerContext(); val p = precise(c)
        sensors.setLowPower(!p)
        env.economy = !p
        peers().economy = c.sharing && !p
        peers().relaxed = !p
        peers().setLive(_state.value.live)
        _awake.value = p
    }
    /** A kívánt GPS-ütem most, fix nélkül (láthatóság, megosztás, néző, navigáció változásakor); ha a telefon mozog, nem szünetel. */
    private fun desiredNow(): Long {
        val c = powerContext()
        val w = desiredGpsIntervalMs(c)
        if (w == PAUSED_GPS_MS && !physicallyStill) return if (precise(c)) ACTIVE_GPS_MS else ECO_GPS_MS
        return if (w == PAUSED_GPS_MS && precise(c) && (_state.value.acc ?: 99.0) > 60.0) STILL_GPS_MS else w
    }
    private var lastMagneticFix: LatLng? = null

    // ───────── Irány (iránytű / GPS) ─────────
    /** Saját irány a térképnek: lassú mozgásnál/állva az iránytű mintaütemében (~30 Hz) simítva, nem csak fixenként (1 mp) frissül,
     *  így a követő kamera forgatása folyamatos. Gyors mozgásnál a GPS-irány (onFix). */
    @Volatile var liveHeading: Double? = null; private set
    private var liveHeadingAt = 0L
    private var stoppedAt: Long? = null   // a követés leállásának ideje (a szűrő rövid leállás után megtartja a horgonyt)
    /** Élő irány (iránytű) simítása. */
    private fun updateLiveHeading(raw: Double) {
        if (headingState.source == HeadingSource.GPS && headingState.angle != null) return
        val t = android.os.SystemClock.elapsedRealtime(); val dt = (t - liveHeadingAt).coerceIn(1L, 200L); liveHeadingAt = t
        val prev = liveHeading
        liveHeading = if (prev == null) raw else ((smoothAngle(prev, raw, 1 - Math.exp(-dt / 150.0)) % 360) + 360) % 360
    }

    // ───────── Vezérlés: engedély, helyek, láthatóság, megosztás ─────────
    /** Lépésérzékelő (ACTIVITY_RECOGNITION) engedély állapota; változáskor az érzékelők újraindulnak. */
    fun setStepsAllowed(a: Boolean) { if (a == stepsAllowed) return; stepsAllowed = a; if (_state.value.tracking) { sensors.stop(); sensors.start(a); _state.update { it.copy(hasStepSensor = sensors.hasStepDetector) } } }

    /** A saját helyek átvétele (Wi-Fi-felismerés). */
    fun setPlaces(p: List<Place>) {
        places = p
        // Tanítás / törlés után azonnal újraértékeljük a legutóbbi felmérést
        val w = _wifi.value
        if (w.scan.isNotEmpty() && System.currentTimeMillis() - w.at < WIFI_STALE_MS) _wifi.value = w.copy(hit = wifiMatcher.update(p, w.scan, w.at), bestScore = wifiMatcher.bestScore)
        else wifiMatcher.reset()
    }
    /** Diagnosztika: a szűrő döntései (állásba lépés / kilépés, horgonykorrekció, áthelyeződés…) időbélyeggel; a Beállításokból másolható. */
    val filterLog = ArrayDeque<String>()
    /** Helyengedély változása. */
    fun setPermissionGranted(g: Boolean) { granted = g; evaluate(); if (g) armStandbyMotion() else disarmStandbyMotion() }
    /** Láthatóság (előtérben, bekapcsolt képernyővel). */
    fun setVisible(v: Boolean) { visible = v; evaluate() }
    /** Az app előtérben látszik-e (az értesítés ilyenkor nem jelez külön). */
    val isVisible get() = visible
    /** Navigáció: megérkezett a címre – innen nem autós (nem rögzít az útra, megállva a szokásos gyalogos szűrés); a kézi autós mód is eddig szólt. */
    fun arrived() {
        if (mode() != TransportMode.CAR) return
        transportState = TransportState(TransportMode.WALK, null, System.currentTimeMillis())
        _state.update { it.copy(manualTransport = null, transport = transportState.mode) }
    }
    /** Közlekedési mód kézi beállítása egy útra (null: automatikus); magától feloldódik, lásd [stepTransport]. */
    fun setManualTransport(m: TransportMode?) {
        val now = System.currentTimeMillis()
        if (m != null) { transportState = TransportState(m, null, now); manualAt = now }
        _state.update { it.copy(manualTransport = m, transport = transportState.mode) }
    }
    /** Megosztás be / ki (bekapcsoláskor a lekérések feloldódnak, mindenki kapja). */
    fun setSharing(on: Boolean) {
        if (_state.value.sharing == on) return
        // Bekapcsolt megosztás: mindenki kapja (a lekérés feloldódik benne)
        if (on && _state.value.pulledBy.isNotEmpty()) { _state.update { it.copy(pulledBy = emptySet()) }; pullSeen.clear(); pullWatched.clear(); pullFixJob?.cancel(); pullLive = false }
        peers().audience = null
        _state.update { it.copy(sharing = on, sharingSince = if (on) System.currentTimeMillis() else null) }
        store.savePrefs(store.loadPrefs().copy(sharing = on))
        if (!on) peers().sendLocation(null) else { lastSent = 0; depStay = null; depStopped = false }
        evaluate()
    }

    /** Navigáció közben a helymeghatározás háttérben is 1 mp-es (megosztás nélkül is). */
    private var navigating = false
    /** Navigáció kezdete / vége (pontos mód). */
    fun setNavigating(on: Boolean) { if (navigating == on) return; navigating = on; if (on) restartWithInterval(ACTIVE_GPS_MS); evaluate() }

    /**
     * Kell-e folyamatos helymeghatározás: látható app, megosztás, navigáció, vagy úton lévő lekérés (élő mód, amíg néz). Tartózkodás
     * közbeni lekérésre nem: arra a csomag a tárolt állapotból megy (lásd answerPull).
     */
    private fun shouldTrack() = granted && (visible || _state.value.sharing || navigating || (pullLive && _state.value.pulledBy.isNotEmpty()))

    // ───────── Esemény-küldés (senki sem néz) ─────────
    /** A saját „elindult” felismerés állapota (ugyanaz a logika, mint a fogadó oldalon: Departure.kt). */
    private var depStay: Stay? = null
    private var depStopped = false
    /** Igaz, ha most indultunk el egy legalább 90 mp-es megállás után (ugyanaz a felismerés, mint korábban a fogadó oldalon: Departure.kt). */
    private fun stayEvent(p: LatLng, at: Long, acc: Double?, stoppedSince: Long?, speed: Double?): Boolean {
        val stopped = stoppedSince != null
        val stopNow = stopped && !depStopped
        depStopped = stopped
        // Megálláskor a horgony a megállás pontja (innen számít a 90 mp-es „álló” idő)
        val prev = if (stopNow) null else depStay
        // Autóban a 90 mp-es állás még lehet piros lámpa / dugó: ott csak a parkolásnyi (3 perces) állás után számít indulásnak
        val (next, departed) = departureStep(prev, p, at, acc, stoppedSince, speed,
            stillAfterMs = if (mode() == TransportMode.CAR) PARKED_AFTER_MS else 90_000L)
        depStay = next
        return departed
    }

    // ───────── Lekérés: csillagozott társ kéri a helyzetünket, a megosztás ki van kapcsolva ─────────
    private val pullSeen = HashMap<String, Long>()
    /** Akik a lekérés óta már néztek is: ha ők abbahagyják (háttér / kikapcsolt képernyő), azonnal vége. */
    private val pullWatched = HashSet<String>()
    private var pullJob: kotlinx.coroutines.Job? = null
    /**
     * A csillagozott társ lekérte a helyzetünket: csak addig megy (neki, csak neki, pontosan), amíg nyitott appal, bekapcsolt
     * képernyővel nézi. Ha háttérbe teszi, lezárja vagy elnavigál a térképen, azonnal vége (ő „megosztás leállt” jelzést kap);
     * ha 15 mp alatt el sem kezdi nézni, szintén. Bekapcsolt megosztásnál nincs teendő.
     */
    fun pullStart(dev: String): Boolean {
        val s = _state.value
        if (s.sharing || !granted) return false
        pullSeen[dev] = System.currentTimeMillis()
        if (dev in s.pulledBy) { answerPull(); return true }          // ismételt kérés (a kérő 15 mp-enként): friss csomag, ha kell
        _state.update { it.copy(pulledBy = it.pulledBy + dev) }
        peers().audience = _state.value.pulledBy
        lastSent = 0
        evaluate()
        answerPull()
        if (pullJob?.isActive != true) pullJob = scope.launch {
            while (_state.value.pulledBy.isNotEmpty()) { kotlinx.coroutines.delay(2000); checkPulls() }
        }
        return true
    }
    /** Lekérések ellenőrzése: nézi → marad; nézte, de már nem → azonnal vége; még el sem kezdte 15 mp alatt → vége. */
    private fun checkPulls() {
        val now = System.currentTimeMillis()
        for (d in _state.value.pulledBy) {
            if (peers().isWatchedBy(d)) { pullWatched.add(d); continue }
            if (d in pullWatched || now - (pullSeen[d] ?: 0L) > PULL_START_MS) pullEnd(d)
        }
    }
    /** Egy lekérés vége: a lekérő „megosztás leállt” jelzést kap, a GPS újraértékelődik. */
    private fun pullEnd(dev: String) {
        if (dev !in _state.value.pulledBy) return
        _state.update { it.copy(pulledBy = it.pulledBy - dev) }
        pullSeen.remove(dev); pullWatched.remove(dev)
        peers().endAudience(dev)
        if (_state.value.pulledBy.isEmpty() && !_state.value.sharing) peers().audience = null
        if (_state.value.pulledBy.isEmpty()) { pullFixJob?.cancel(); stayWatchJob?.cancel(); pullLive = false }
        evaluate()
    }

    // ───────── Legutóbbi ismert pont (a lekérésre küldött csomaghoz) ─────────
    private var lastPt: LatLng? = null; private var lastPtAt = 0L; private var lastPtAcc: Double? = null
    /** Egy mért pont megjegyzése (csak elég pontos, legfeljebb 100 m-es; a régebbi nem írja felül az újabbat). */
    private fun notePoint(p: LatLng, acc: Double?, t: Long) { if ((acc ?: 50.0) <= 100.0 && t >= lastPtAt) { lastPt = p; lastPtAt = t; lastPtAcc = acc } }
    /**
     * A legutóbbi ismert helyzet (pont, mikor, pontosság): a legutóbbi mért pont, vagy ha a követő állapota frissebb, abból
     * (tartózkodásnál a hely pontja, úton a jelölt hely). Az idő mindig a valódi mérési idő.
     */
    private fun lastKnown(): Triple<LatLng, Long, Double?>? {
        val v = visits; val lp = lastPt
        if (lp != null && (v == null || lastPtAt >= v.lastObs)) return Triple(lp, lastPtAt, lastPtAcc)
        if (v != null) return if (v.confirmed && v.outsideSince == null) stayPoint(v).let { (p, a) -> Triple(p, v.lastNear, a) } else Triple(LatLng(v.lat, v.lng), v.lastObs, 50.0)
        return null
    }
    /**
     * A tartózkodás pontja: mentett helyen a tanított pont (a legutóbbi ponthoz, különben a középponthoz legközelebbi), máshol
     * a legutóbbi mért pont, ha a helyen belül van és a tartózkodás alatt mértük, különben a középpont. Mellette a pontosság (m).
     */
    private fun stayPoint(v: StayState): Pair<LatLng, Double> {
        val c = LatLng(v.lat, v.lng)
        val lp = lastPt?.takeIf { lastPtAt >= v.since && distanceMeters(it, c) <= VISIT_RADIUS_M }
        places.firstOrNull { it.id == v.placeId }?.spots?.minByOrNull { distanceMeters(LatLng(it.lat, it.lng), lp ?: c) }?.let { return LatLng(it.lat, it.lng) to 10.0 }
        if (lp != null) return lp to (lastPtAcc ?: 30.0).coerceAtLeast(5.0)
        return c to 50.0
    }

    // ───────── Jelenlét bizonyítéka mérés nélkül ─────────
    /** Az utolsó ott mérés óta ugyanazon a Wi-Fi-hálózaton, megszakítás nélkül (Wi-Fi-vel nem lehet messzire menni). */
    private fun wifiVerified(): Boolean { if (visits == null || measuredNearAt == 0L) return false; return wifiSince != 0L && wifiSince <= measuredNearAt }
    /** Az utolsó ott mérés óta nem jött mozgásjel (a jelentős-mozgás érzékelő végig élesítve volt). */
    private fun quietVerified(): Boolean { if (visits == null || measuredNearAt == 0L) return false; return quietSince != 0L && quietSince <= measuredNearAt }
    /** Lekérésnél (valaki néz) elég erős-e a bizonyíték: friss ott mérés vagy ugyanaz a Wi-Fi. A „nem mozdult” itt kevés: az érzékelő
     *  percekkel késve is jelezhet, és a társ addig a régi helyet látná. */
    private fun pullVerified(now: Long): Boolean = visits?.let { it.confirmed && it.outsideSince == null } == true && measuredNearAt > 0L &&
        (now - measuredNearAt <= PRESENT_FRESH_MS || wifiVerified())
    /**
     * Most is ott vagyunk-e a megerősített tartózkodás helyén mérés nélkül: épp most mértük ott (≤ 1 perce), vagy azóta ugyanazon a
     * Wi-Fi-n maradtunk, vagy a jelentős-mozgás érzékelő azóta nem jelzett (a telefon nem mozdult).
     */
    private fun stayVerified(now: Long): Boolean {
        return visits?.verifiedAt(now, wifiSince, quietSince, measuredNearAt) == true
    }
    /** Ha a jelenlét bizonyított, a tartózkodás most is ott mértnek számít (mentés percenként, napló). @return az új állapot, vagy null. */
    private fun confirmPresence(now: Long): StayState? {
        val v = visits ?: return null
        if (!stayVerified(now)) return null
        val n = v.presentAt(now)
        visits = n
        if (n.lastObs - (visitsSaved?.lastObs ?: 0L) >= 60_000L) { store.saveStays(n); visitsSaved = n }
        journal.observe(n, v.lastObs, LatLng(n.lat, n.lng), null, null, now)
        _state.update { it.copy(place = n.legacyPlace(), stay = n.current(), prevStay = n.prev) }
        return n
    }

    // ───────── Készenléti mozgásjel (jelentős mozgás), amikor a követés nem fut ─────────
    // Követés közben a DeviceSensors figyel; készenlétben ez az egy, hardveres, mindig-bekapcsolt (minimális fogyasztású) érzékelő:
    // ha nem jelez, a telefon nem mozdult (bizonyíték), ha jelez, 3 perc múlva olcsó ellenőrzés jön (gyors indulás-felismerés).
    private val sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
    private val sigMotion: android.hardware.Sensor? = sensorManager.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION)
    private var standbyArmed = false
    /** Mióta nem volt mozgásjel (az élesítés vagy az utolsó jelzés óta); 0 = nem figyeltük. */
    private var quietSince = 0L
    /** Az utolsó ott mérés utáni első mozgásjel (az indulás valószínű ideje, ha nincs Wi-Fi-vesztés). */
    private var motionRunStart = 0L
    /** A következő soron kívüli (olcsó) ellenőrzés ideje: mozgásjel után, illetve úton / kint az indulás és érkezés gyors felismeréséhez. */
    private var quickCheckAt = 0L; private var lastMotionCheck = 0L
    private val standbyTrigger = object : android.hardware.TriggerEventListener() {
        override fun onTrigger(e: android.hardware.TriggerEvent?) { scope.launch(Dispatchers.Main) { onStandbyMotion() } }
    }
    /** Élesítés (ha a követés nem fut és van engedély); egyszeri érzékelő, jelzés után újra kell. */
    private fun armStandbyMotion() {
        val sm = sigMotion ?: return
        if (standbyArmed || job?.isActive == true || !granted) return
        standbyArmed = runCatching { sensorManager.requestTriggerSensor(standbyTrigger, sm) }.getOrDefault(false)
        if (standbyArmed && quietSince == 0L) quietSince = System.currentTimeMillis()
    }
    /** Leállítás (követés közben a DeviceSensors figyel); a „nem mozdult” bizonyíték ilyenkor megszűnik. */
    private fun disarmStandbyMotion() {
        if (standbyArmed) sigMotion?.let { runCatching { sensorManager.cancelTriggerSensor(standbyTrigger, it) } }
        standbyArmed = false; quietSince = 0L
    }
    /** Mozgásjel készenlétben: a bizonyíték megszűnik; tartózkodásnál (ha nem ugyanazon a Wi-Fi-n vagyunk) 3 perc múlva ellenőrzés. */
    private fun onStandbyMotion() {
        val now = System.currentTimeMillis()
        standbyArmed = false; quietSince = 0L
        if (motionRunStart <= (visits?.lastNear ?: 0L)) motionRunStart = now
        armStandbyMotion()
        if (visits?.confirmed == true && !wifiVerified() && quickCheckAt == 0L && now - lastMotionCheck >= 10 * 60_000L) {
            quickCheckAt = now + 3 * 60_000L; lastMotionCheck = now
        }
        if (_state.value.pulledBy.isNotEmpty()) answerPull()
    }

    // ───────── Lekérés a naplóból ─────────
    /** Az akkuszint most (a rendszer tárolt állapotából, érzékelők nélkül is). */
    private fun batteryNow(): Double? = runCatching {
        ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.let { i ->
            val l = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
            if (l >= 0 && sc > 0) Math.round(l * 100.0 / sc).toDouble() else null
        }
    }.getOrNull() ?: _state.value.battery?.toDouble()
    /** Mikor ment ki utoljára friss (igazolt vagy most mért) válasz lekérésre: ha nem jön, a kérő megtudja az okát (OurPlaceApp). */
    @Volatile var pullFreshAt = 0L; private set
    private var pullFixJob: Job? = null
    private var pullPackAt = 0L
    /** Úton lévő lekérés: élő mód (folyamatos GPS, előrejelzéssel szinkron küldés), amíg néz és amíg meg nem érkezünk. */
    private var pullLive = false
    /**
     * Lekérésre válasz a lehető legkevesebb méréssel, de úton élőben:
     *  • fut a követés (látható app, navigáció, élő lekérés): a következő fix megy (úton a háttérbe tett app is élő marad);
     *  • tartózkodás bizonyítékkal (ugyanazon a Wi-Fi-n / nem mozdult): a csomag azonnal, GPS nélkül;
     *  • tartózkodás bizonyíték nélkül: a csomag (a hely, a valódi idejével), majd egy olcsó (Wi-Fi / cella) pont dönt: ott vagyunk →
     *    igazolt csomag; nem → élő mód;
     *  • úton: élő mód – ugyanaz, mint a megosztásnál nézés közben (1 mp-es GPS, a fogadó előrejelzésével szinkron küldés), így a
     *    jelölő nála akadás és túlfutás nélkül halad. Megérkezéskor (megerősített tartózkodás) a GPS leáll, a csomag megy tovább.
     */
    private fun answerPull() {
        if (_state.value.pulledBy.isEmpty()) return
        if (job?.isActive == true) { lastSent = 0; if (visits?.current() == null) pullLive = true; return }
        if (pullFixJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (pullVerified(now) && confirmPresence(now) != null) {
            if (now - pullPackAt >= 5_000L) sendPack(now, true)
            watchStay()
            return
        }
        val v = visits
        if (v != null && v.confirmed && v.outsideSince == null) {
            sendPack(now, false)
            pullFixJob = scope.launch(Dispatchers.Main) { checkStay() }
        } else {
            // Úton: régi pontot nem mutatunk (a friss élő pont 1–3 mp múlva jön), csak ha az utolsó pont friss
            if (lastKnown()?.second?.let { now - it <= 60_000L } == true) sendPack(now, false)
            goLive()
        }
    }
    /** Élő mód a lekérésre (úton): a követés elindul, és amíg néz, pontos (1 mp-es) módban fut. */
    private fun goLive() {
        if (pullLive && job?.isActive == true) return
        pullLive = true
        logNote("lekérés: úton – élő mód, amíg néz")
        evaluate()
    }
    /**
     * Megérkeztünk (megerősített tartózkodás, és a pont a helyen belül van) élő lekérés közben: a GPS leáll, a további kérésekre a
     * csomag megy (mérés nélkül). Ha a pont kint van (az indulás még nem biztos), az élő mód marad.
     */
    private fun endLiveOnArrival(vs: StayState?) {
        if (!pullLive || vs?.current() == null || vs.outsideSince != null) return
        pullLive = false
        logNote("lekérés: megérkezett – élő mód vége, csomag GPS nélkül")
        scope.launch(Dispatchers.Main) { if (!pullLive) evaluate() }
        watchStay()     // amíg néz, kétpercenként ellenőrzünk: ha továbbmegyünk, újra élő mód
    }
    /** A csomag: igazolt tartózkodásnál a hely pontja most; különben a legutóbbi ismert pont a valódi idejével (a tartózkodással, az előzővel). */
    private fun sendPack(now: Long, verified: Boolean) {
        val v = visits; val stay = v?.current()
        val m = if (verified && v != null && stay != null) {
            val (pt, acc) = stayPoint(v)
            LocationMessage(pt.lat, pt.lng, now, acc, 0.0, null, batteryNow(), null, stay.since, TransportMode.WALK,
                v.legacyPlace(), stay = stay, prev = v.prev)
        } else {
            val (p, t, acc) = lastKnown() ?: return
            LocationMessage(p.lat, p.lng, t, acc, null, null, batteryNow(), null, null, null, v?.legacyPlace(), stay = stay, prev = v?.prev)
        }
        pullPackAt = now
        if (verified) pullFreshAt = now
        powerStats.onSent()
        peers().sendPulled(m)
    }
    /** Amíg néznek, és a tartózkodást nem az ugyanott maradt Wi-Fi igazolja: ennyi időnként újra mérünk (az indulás ne maradjon rejtve). */
    private val PULL_RECHECK_MS = 2 * 60_000L
    private var stayWatchJob: Job? = null
    /**
     * Tartózkodás közbeni lekérés: amíg néz, kétpercenként ellenőrzés (ugyanazon a Wi-Fi-n maradva mérés nélkül). Az ellenőrzés
     * [checkStay]: ott vagyunk → igazolt csomag; nem → élő mód. Így ha közben elindulunk (pl. a boltból haza), a társ legfeljebb
     * két percig látja a régi helyet, nem addig, amíg az appot meg nem nyitjuk.
     */
    private fun watchStay() {
        if (stayWatchJob?.isActive == true) return
        stayWatchJob = scope.launch(Dispatchers.Main) {
            while (true) {
                delay(PULL_RECHECK_MS)
                if (_state.value.pulledBy.isEmpty() || job?.isActive == true) return@launch
                if (pullFixJob?.isActive == true || wifiVerified()) continue
                pullFixJob = scope.launch(Dispatchers.Main) { checkStay() }
                pullFixJob?.join()
                if (job?.isActive == true) return@launch            // élő módba váltott: onnan a követés küldi a pontokat
            }
        }
    }

    /**
     * Tartózkodás bizonyíték nélkül: egy pont dönt – ott vagyunk (igazolt csomag, GPS nélkül), vagy nem (élő mód). Ha az utolsó
     * ott mérés óta mozgásjel jött, műholdas pont dönt (a Wi-Fi / cella 80–150 m-t is tévedhet: a közeli bolt és az otthon között
     * nem tesz különbséget); különben előbb az olcsó.
     */
    private suspend fun checkStay() {
        val wl = (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:pull").apply { setReferenceCounted(false); acquire(60_000L) }
        try {
            val f = locate(high = motionRunStart > measuredNearAt || quietSince == 0L)
            if (_state.value.pulledBy.isEmpty() || job?.isActive == true) return
            if (f == null) { goLive(); return }
            val t = minOf(f.at ?: System.currentTimeMillis(), System.currentTimeMillis())
            val vs = trackPlace(LatLng(f.lat, f.lng), wifiMatcher.active(t)?.placeId, t, f.acc, leftHint = departHint(), arriveHint = wifiBackAt)
            _state.update { it.copy(place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev) }
            val there = vs?.current() != null && vs.outsideSince == null && vs.lastNear == t
            logNote("lekérés: ${if (there) "ott vagyok – igazolva" else "nem ott – élő mód"} (±${f.acc?.toInt() ?: "?"} m)")
            if (there) { sendPack(System.currentTimeMillis(), true); watchStay() } else goLive()
        } finally { if (wl.isHeld) wl.release() }
    }

    /** Követés be/ki és az energia-mód újraszámolása (láthatóság, megosztás, navigáció, néző változásakor). */
    fun evaluate() {
        applyPowerMode()
        if (!shouldTrack()) { if (job != null || _state.value.tracking) stopTracking(); return }
        val want = desiredNow()
        if (job?.isActive == true) restartWithInterval(want)
        else { curInterval = want; _state.update { it.copy(gpsIntervalMs = want) }; pausedSince = if (want == PAUSED_GPS_MS) System.currentTimeMillis() else 0L; startTracking(want) }
        updateDeepSleep()
    }
    init {
        // A tárolt tartózkodás azonnal látszik (nem csak az első mérés után)
        _state.update { it.copy(place = visits?.legacyPlace(), stay = visits?.current(), prevStay = visits?.prev) }
        // A „nézem”-jelzés változása (valaki megnyitotta / bezárta az appot): pontos ↔ takarékos mód.
        // Nem azonnali indítás: a gráf felépítése közben a peers() még nem hívható.
        // Valaki most kezdett nézni: azonnal megy egy pont (ne a következő küldési időre várjon)
        scope.launch(Dispatchers.Main) { var was = false; peers().watched.collect { w ->
            if (w && !was) lastSent = 0
            was = w
            // A lekérő abbahagyta a nézést (háttérbe tette / lezárta): a lekérés azonnal leáll, nem vár a következő ellenőrzésig
            if (!w && _state.value.pulledBy.isNotEmpty()) checkPulls()
            evaluate()
        } }
    }

    // ───────── Követés indítása / leállítása ─────────
    private fun startTracking(interval: Long) {
        if (job?.isActive == true) return
        // Rövid leállás (pl. képernyőzár megosztás nélkül) után a szűrő megtartja az állás-horgonyt, így feloldáskor nem indul újra csúszkáló Kalman-követéssel
        stoppedAt?.let { if (System.currentTimeMillis() - it > 10 * 60_000L) filter = newFilter() }; stoppedAt = null
        disarmStandbyMotion()
        dropStaleMode(System.currentTimeMillis())
        sensors.start(stepsAllowed); env.start()
        _state.update { it.copy(tracking = true, error = null, hasStepSensor = sensors.hasStepDetector) }
        job = scope.launch {
            // Az őrkutya (újrafeliratkozás, gyors fix) navigáció közben háttérben is fut
            launch { holdWhileStill() }
            if (interval == PAUSED_GPS_MS) return@launch          // takarékos állás: GPS ki, a mozgásérzékelők ébresztenek
            // Takarékos módban (senki sem néz) a pontok kötegelve jönnek: a CPU a köteg között alhat
            val batch = if (interval >= ECO_GPS_MS && !precise(powerContext())) ECO_BATCH_MS else 0L
            location.fixes(interval, batch) { visible || navigating }.catch { e -> _state.update { s -> s.copy(error = if (e is SecurityException) "denied" else "error") } }
                .collect { onFix(it) }
        }
    }

    /**
     * Állva tartás: sok telefon álló helyzetben (a mozgásérzékelő szerint) leállítja a műholdas frissítést, ilyenkor
     * nem jön új fix, és a helyzet „keresés…”-re, a társaknál elavultra váltana. Ha 8 mp óta nincs fix, de a telefon
     * a gyorsulásmérő szerint is mozdulatlan (és lépés sem volt), a helyzet változatlan: frissnek tartjuk, és (megosztásnál)
     * a társaknak is újraküldjük. Az első mozdulatra a valódi fixek veszik át.
     */
    private suspend fun holdWhileStill() {
        while (true) {
            kotlinx.coroutines.delay(3000)
            val now = System.currentTimeMillis(); val s = _state.value
            updateDeepSleep(now)
            recordPower(now)
            // Biztonsági háló: kikapcsolt képernyővel semmi sem „látható” – ha valamiért bent ragadt (pl. elmaradt életciklus-jelzés), itt elengedjük
            if (visible && !(ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive) {
                logNote("láthatóság bent ragadt kikapcsolt képernyővel – visszaállítva")
                scope.launch(Dispatchers.Main) { setVisible(false); peers().setWatching(false) }
            }
            val p = s.point ?: continue
            val paused = curInterval == PAUSED_GPS_MS
            if ((!paused && now - lastFixAt < 8000) || !physicallyStill || stepping || sensors.steps.active(now)) continue
            if ((s.acc ?: 99.0) > 60.0) continue
            val vs = trackPlace(p, wifiMatcher.active(now)?.placeId, now, s.acc)
            endLiveOnArrival(vs)
            _state.update { it.copy(at = now, still = true, place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev) }
            // Szüneteltetett GPS mellett nem jön fix, ami a módot frissítené: a hosszú állás itt is leváltja az autós / biciklis módot
            stepMode(0.0, now, walking = null, stillForMs = now - (s.stoppedSince ?: now))
            // Álló helyzetben is csak akkor megy, ha valaki néz (az elindulás-felismeréshez itt is frissül az állapot)
            if (s.sharing) stayEvent(p, now, s.acc, s.stoppedSince ?: now, 0.0)
            if (s.live) {
                val m = LocationMessage(p.lat, p.lng, now, s.acc, 0.0, s.heading, s.battery?.toDouble(), s.sharingSince, s.stoppedSince ?: now, mode(),
                    vs?.legacyPlace(), stay = vs?.current(), prev = vs?.prev)
                if (peers().watched.value && now - lastSent >= publishEveryMs(precise(powerContext()), visible, true)) {
                    lastSent = now; lastLive = m; powerStats.onSent()
                    peers().sendLocation(m, toAll = false)
                } else peers().remember(m)
            }
        }
    }
    private var lastFixAt = 0L

    /** A helymeghatározás és az érzékelők leállítása. */
    private fun stopTracking() {
        measure.onStop(System.currentTimeMillis())
        job?.cancel(); job = null; sensors.stop(); env.stop(); physicallyStill = false
        stoppedAt = System.currentTimeMillis(); anchorForWake = null; recentFixes.clear(); lastCalm = false
        pausedSince = 0L; _deepSleep.value = false
        _state.update { it.copy(tracking = false) }
        // Készenlét: a mozgásérzékelő élesedik; a friss (≤ 1 perces) ott-mérés átkerül, így a „nem mozdult” bizonyíték azonnal él
        armStandbyMotion()
        confirmPresence(System.currentTimeMillis())
    }

    /** A GPS újraindítása új időközzel (ha változott). */
    private fun restartWithInterval(ms: Long) {
        if (ms == curInterval) return
        curInterval = ms; _state.update { it.copy(gpsIntervalMs = ms) }
        pausedSince = if (ms == PAUSED_GPS_MS) System.currentTimeMillis() else 0L
        updateDeepSleep()
        job?.cancel(); job = null
        if (shouldTrack()) startTracking(ms)
    }

    // ───────── Egy fix teljes feldolgozása ─────────
    private fun onFix(raw: RawFix) {
        dropStaleMode(System.currentTimeMillis())
        lastFixAt = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        val at = raw.at ?: now
        if (now - at > 30_000 || at > now + 60_000 || !raw.lat.isFinite() || !raw.lng.isFinite()) return
        // Járás-jelzés: gyorsulásmérős járásminta VAGY friss lépésesemény (a lépésérzékelő független, alacsony fogyasztású bizonyíték)
        val stepEvidence = stepping || sensors.steps.active(now)
        val input = raw.copy(stepping = stepEvidence, steps = if (sensors.hasStepDetector) sensors.steps.countSince(now, STEP_BUDGET_MS) else null, physStill = physicallyStill,
            vehicle = mode() == TransportMode.CAR)
        val f = filter.filter(input)
        // A mérésbe az eldobott fix is bekerül: a szűrő állapotát az is alakíthatja (pl. hosszú szünet utáni durva fixek).
        measure.onFix(now, input, physicallyStill, stepping, compass, curInterval, f, null)
        if (f.dropped) return
        f.note?.let { n ->
            filterLog.addLast("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(now))} ${f.mode} ±${f.acc?.toInt() ?: "?"} m · $n")
            while (filterLog.size > 300) filterLog.removeFirst()
        }
        val still = f.mode == "still"
        if (still) recentFixes.addLast(FixLite(raw.lat, raw.lng, raw.acc)) else recentFixes.clear()
        while (recentFixes.size > 40) recentFixes.removeFirst()
        val applied = applyPlaces(places, LatLng(f.lat, f.lng))
        // Wi-Fi: ha a telefon egy tanított pont mintáját látja, ott marad a pont (állva, vagy lépések nélküli „mozgásnál” = GPS-csúszás)
        val snapped = wifiSnap(places, wifiMatcher.active(now), applied.point, still, stepEvidence)
        val shown = snapped ?: applied.point
        // Mágneses elhajlás: az iránytű a valódi északhoz igazítva (a pozíció ismeretében, ritkán frissítve)
        if (lastMagneticFix == null || distanceMeters(lastMagneticFix!!, LatLng(f.lat, f.lng)) > 20_000) {
            lastMagneticFix = LatLng(f.lat, f.lng)
            sensors.declination = android.hardware.GeomagneticField(f.lat.toFloat(), f.lng.toFloat(), 0f, now).declination.toDouble()
        }
        headingState = hybridHeading(headingState, f.speed, f.bearing, compass)
        if (headingState.source == HeadingSource.GPS && headingState.angle != null) liveHeading = headingState.angle
        stepMode(f.speed, now,
            walking = if (sensors.hasStepDetector) sensors.steps.active(now) else null, stillForMs = f.stoppedSince?.let { now - it })
        anchorForWake = f.anchor
        // Horgony mentése: csak legalább 1 perce tartó állás után, és ha változott (vagy 5 percenként)
        val an = f.anchor
        if (still && an != null && f.stoppedSince != null && now - f.stoppedSince >= 60_000 &&
            (savedAnchor == null || distanceMeters(savedAnchor!!, an) > 0.5 || now - savedAnchorAt > 5 * 60_000)) {
            savedAnchor = an; savedAnchorAt = now; store.saveAnchor(an, now)
        }
        val vs = trackPlace(shown, if (snapped != null) wifiMatcher.active(now)?.placeId else null, now, f.acc, mode = mode())
        endLiveOnArrival(vs)
        val s = _state.value
        val next = s.copy(place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev, point = shown, rawPoint = LatLng(f.lat, f.lng), acc = f.acc, speed = f.speed, heading = headingState.angle,
            at = at, still = still, stoppedSince = f.stoppedSince, transport = mode(), placeShiftM = applied.shiftM, wifiSnapped = snapped != null, error = null)
        _track.value = appendTrackPoint(_track.value, TrackPoint(shown.lat, shown.lng, at), now)
        _state.value = next
        // Utolsó hely mentése (csak elég pontos fixből, legfeljebb 15 mpenként); a szűrőhöz és a küldéshez nem nyúl
        if ((f.acc ?: Double.MAX_VALUE) <= 50.0 && now - lastSavedAt > 15_000) { lastSavedAt = now; store.saveLastPos(shown) }

        val pm = peers()
        val calm = still && f.stoppedSince != null && now - f.stoppedSince >= CALM_AFTER_MS && !stepEvidence && now > envWakeUntil
        lastCalm = calm
        val ctxP = powerContext(); val isPrecise = precise(ctxP)
        // Élő módban mozgás közben előrejelzéses küldés (DeadReckoning.kt): a fogadó ugyanazt jósolja, mi csak eltérésnél (vagy 5 mp-enként) küldünk
        // Küldés csak annak, aki NÉZ (nyitott app, bekapcsolt képernyő, a képen vagyunk) – navigáció, saját követés, rögzítés közben is:
        // a GPS ilyenkor nekünk fut, a társnak nem kell. Az elindulást a saját telefonunk ismeri fel, és csak egy „elindult” jelzés
        // megy ki mindenkinek (helyzet nélkül); aki kíváncsi, megnézi.
        if (next.sharing && stayEvent(shown, at, f.acc, f.stoppedSince, f.speed)) pm.sendDeparture(at)
        val due = next.live && (pm.watched.value && (if (isPrecise && !still) shouldSendLive(now, lastSent, lastLive, shown.lat, shown.lng, f.speed, headingState.angle, pm.sharedLine)
                                   else shouldPublishLocation(true, now, lastSent, publishEveryMs(isPrecise, visible, still))))
        if (next.live) {
            val m = LocationMessage(shown.lat, shown.lng, at, f.acc, f.speed, headingState.angle, next.battery?.toDouble(),
                next.sharingSince, f.stoppedSince, mode(), vs?.legacyPlace(), stay = vs?.current(), prev = vs?.prev)   // eredeti mérési idő: elavult mérést nem álcázunk frissnek
            if (due) { lastSent = now; lastLive = m; powerStats.onSent(); pm.sendLocation(m, toAll = false) }
            else pm.remember(m)          // nem megy ki, de a csatlakozó néző azonnal ezt kapja (nem kell a következő mérésre várnia)
            if (next.pulledBy.isNotEmpty()) pullFreshAt = now
        }
        // Energia (PowerMode.kt): pontos módban 1 mp (tartósan állva 3 mp); takarékosban mozgásban 10 mp, tartós állásnál a GPS szünetel.
        // Ritkítás / szüneteltetés csak akkor, ha a telefon fizikailag sem mozog, és nem jött friss mozgásjel.
        val woke = stepEvidence || now <= envWakeUntil || !physicallyStill || movementWake(f.lat, f.lng, raw.speed, raw.acc, f.anchor)
        var want = desiredGpsIntervalMs(ctxP)
        if (isPrecise) { if (want > ACTIVE_GPS_MS && (navigating || woke)) want = ACTIVE_GPS_MS }
        else if (want == PAUSED_GPS_MS && woke) want = ECO_GPS_MS
        // Néző mellett csak pontos helyzettel szünetel a GPS: pontatlan pontot nem tartunk frissnek, így a „még itt vagyok” nem menne
        if (isPrecise && want == PAUSED_GPS_MS && (f.acc ?: 99.0) > 60.0) want = STILL_GPS_MS
        restartWithInterval(want)
    }

    /** A motor lezárása. */
    fun shutdown() { stopTracking(); disarmStandbyMotion(); scope.cancel() }
}
