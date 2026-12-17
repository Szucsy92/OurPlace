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
//   • Tartózkodások (bármely helyen érkezés / indulás, mentett helyen névvel), és ritka ellenőrzésük, amikor a követés nem fut
//     (Wi-Fi-váltás, 30 percenként)
//   • Wi-Fi-felismerés
//   • Energia-mód: pontos (látható / navigáció / néző) vagy takarékos (ritkított, állva szünetelő GPS)
//   • Irány (iránytű / GPS)
//   • Vezérlés: engedély, láthatóság, megosztás, navigáció, közlekedés
//   • Lekérés – csillagozott társ kéri kikapcsolt megosztás mellett: csak neki, csak amíg néz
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
    private fun trackPlace(p: LatLng, wifiPlaceId: String?, now: Long, acc: Double?, leftHint: Long = 0L, arriveHint: Long = 0L): StayState? {
        val v = updateVisits(visits, places, p, acc, now, wifiPlaceId, leftHint, arriveHint)
        visits = v
        if (v != null) {
            val old = visitsSaved
            // Mentés: ha változott a tartózkodás, vagy percenként (az utolsó ott mért idő miatt)
            if (old == null || old.since != v.since || old.confirmed != v.confirmed || old.prev != v.prev || old.placeId != v.placeId || v.lastObs - old.lastObs >= 60_000) {
                store.saveStays(v); visitsSaved = v
            }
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
    /** Hálózatváltás (AppGraph): Wi-Fi-n vagyunk-e most. */
    fun onNetwork(onWifi: Boolean) {
        val now = System.currentTimeMillis()
        if (!onWifi && lostSince == 0L) { lostSince = now; lastLossStart = now; lossTries = 0 }
        if (onWifi && lostSince != 0L) { if (now - lostSince >= 60_000L) { wifiBackAt = now; backChecked = false }; lostSince = 0L }
        placeTick(now)
    }
    /** Ritka helyellenőrzés (4 percenkénti ébresztéskor és hálózatváltáskor); követés közben nem kell, a fixek úgyis jönnek. */
    fun placeTick(now: Long = System.currentTimeMillis()) {
        if (job?.isActive == true || placeChecking || !granted) return
        val high = when {
            lostSince != 0L && lossTries < 2 && now - lostSince >= 4 * 60_000L * (lossTries + 1) -> { lossTries++; true }
            !backChecked && now - wifiBackAt >= 20_000L -> { backChecked = true; true }
            now - lastPlaceCheck >= 30 * 60_000L -> false
            else -> return
        }
        lastPlaceCheck = now; placeChecking = true
        val wl = (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:place").apply { setReferenceCounted(false); acquire(40_000L) }
        scope.launch(Dispatchers.Main) {
            try {
                val f = location.single(high) ?: return@launch
                if ((f.acc ?: 99.0) > 80.0 || job?.isActive == true) return@launch   // pontatlan pont nem dönt; közben indult követés: az dönt
                val t = System.currentTimeMillis()
                // Az indulás / érkezés ideje a Wi-Fi elvesztése / visszatérése, ha a két mérés közé esik (Visits.kt dönt)
                val vs = trackPlace(LatLng(f.lat, f.lng), wifiMatcher.active(t)?.placeId, t, f.acc, leftHint = lastLossStart, arriveHint = wifiBackAt)
                _state.update { it.copy(place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev) }
                logNote("helyellenőrzés (${if (high) "műholdas" else "takarékos"}): ${vs?.current()?.let { (it.name ?: "itt") + " – tartózkodás" } ?: if (vs?.confirmed == false) "úton / új helyen" else "–"}")
            } finally { placeChecking = false; if (wl.isHeld) wl.release() }
        }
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
    /** Lépés, járás vagy a mozdulatlanság vége: csak a szüneteltetett GPS-t ébreszti (máskor a fixek úgyis jönnek). */
    private fun wakeIfPaused() { if (curInterval == PAUSED_GPS_MS) motionWake() }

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
            wakeLockHeld(c, ds), c.navigating, _state.value.battery)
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
    /** A kívánt GPS-ütem most, fix nélkül (láthatóság, megosztás, néző, navigáció változásakor). */
    private fun desiredNow(): Long {
        val w = desiredGpsIntervalMs(powerContext())
        return if (w == PAUSED_GPS_MS && !physicallyStill) ECO_GPS_MS else w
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
    fun setPermissionGranted(g: Boolean) { granted = g; evaluate() }
    /** Láthatóság (előtérben, bekapcsolt képernyővel). */
    fun setVisible(v: Boolean) { visible = v; evaluate() }
    /** Az app előtérben látszik-e (az értesítés ilyenkor nem jelez külön). */
    val isVisible get() = visible
    /** Navigáció: megérkezett a címre – innen nem autós (nem rögzít az útra, megállva a szokásos gyalogos szűrés); kézi autós mód marad. */
    fun arrived() {
        if (_state.value.manualTransport != null || transportState.mode != TransportMode.CAR) return
        transportState = TransportState(TransportMode.WALK, null, System.currentTimeMillis())
        _state.update { it.copy(transport = transportState.mode) }
    }
    /** Közlekedési mód kézi beállítása (null: automatikus). */
    fun setManualTransport(m: TransportMode?) {
        transportState = updateTransport(transportState, _state.value.speed, System.currentTimeMillis(), m)
        _state.update { it.copy(manualTransport = m, transport = transportState.mode) }
    }
    /** Megosztás be / ki (bekapcsoláskor a lekérések feloldódnak, mindenki kapja). */
    fun setSharing(on: Boolean) {
        if (_state.value.sharing == on) return
        // Bekapcsolt megosztás: mindenki kapja (a lekérés feloldódik benne)
        if (on && _state.value.pulledBy.isNotEmpty()) { _state.update { it.copy(pulledBy = emptySet()) }; pullSeen.clear(); pullWatched.clear() }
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

    /** Kell-e helymeghatározás: látható app, megosztás / lekérés, vagy navigáció. */
    private fun shouldTrack() = granted && (visible || _state.value.live || navigating)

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
        val (next, departed) = departureStep(prev, p, at, acc, stoppedSince, speed)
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
        if (dev in s.pulledBy) return true
        _state.update { it.copy(pulledBy = it.pulledBy + dev) }
        peers().audience = _state.value.pulledBy
        lastSent = 0
        evaluate()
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
        evaluate()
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
            _state.update { it.copy(at = now, still = true, place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev) }
            // Szüneteltetett GPS mellett nem jön fix, ami a módot frissítené: a hosszú állás itt is leváltja az autós / biciklis módot
            transportState = updateTransport(transportState, 0.0, now, s.manualTransport, stillForMs = now - (s.stoppedSince ?: now))
            if (s.transport != transportState.mode) _state.update { it.copy(transport = transportState.mode) }
            // Álló helyzetben is csak akkor megy, ha valaki néz (az elindulás-felismeréshez itt is frissül az állapot)
            if (s.sharing) stayEvent(p, now, s.acc, s.stoppedSince ?: now, 0.0)
            if (s.live) {
                val m = LocationMessage(p.lat, p.lng, now, s.acc, 0.0, s.heading, s.battery?.toDouble(), s.sharingSince, s.stoppedSince ?: now, transportState.mode,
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
        lastFixAt = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        val at = raw.at ?: now
        if (now - at > 30_000 || at > now + 60_000 || !raw.lat.isFinite() || !raw.lng.isFinite()) return
        // Járás-jelzés: gyorsulásmérős járásminta VAGY friss lépésesemény (a lépésérzékelő független, alacsony fogyasztású bizonyíték)
        val stepEvidence = stepping || sensors.steps.active(now)
        val input = raw.copy(stepping = stepEvidence, steps = if (sensors.hasStepDetector) sensors.steps.countSince(now, STEP_BUDGET_MS) else null, physStill = physicallyStill,
            vehicle = transportState.mode == TransportMode.CAR)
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
        transportState = updateTransport(transportState, f.speed, now, _state.value.manualTransport,
            walking = if (sensors.hasStepDetector) sensors.steps.active(now) else null, stillForMs = f.stoppedSince?.let { now - it })
        anchorForWake = f.anchor
        // Horgony mentése: csak legalább 1 perce tartó állás után, és ha változott (vagy 5 percenként)
        val an = f.anchor
        if (still && an != null && f.stoppedSince != null && now - f.stoppedSince >= 60_000 &&
            (savedAnchor == null || distanceMeters(savedAnchor!!, an) > 0.5 || now - savedAnchorAt > 5 * 60_000)) {
            savedAnchor = an; savedAnchorAt = now; store.saveAnchor(an, now)
        }
        val vs = trackPlace(shown, if (snapped != null) wifiMatcher.active(now)?.placeId else null, now, f.acc)
        val s = _state.value
        val next = s.copy(place = vs?.legacyPlace(), stay = vs?.current(), prevStay = vs?.prev, point = shown, rawPoint = LatLng(f.lat, f.lng), acc = f.acc, speed = f.speed, heading = headingState.angle,
            at = at, still = still, stoppedSince = f.stoppedSince, transport = transportState.mode, placeShiftM = applied.shiftM, wifiSnapped = snapped != null, error = null)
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
                next.sharingSince, f.stoppedSince, transportState.mode, vs?.legacyPlace(), stay = vs?.current(), prev = vs?.prev)   // eredeti mérési idő: elavult mérést nem álcázunk frissnek
            if (due) { lastSent = now; lastLive = m; powerStats.onSent(); pm.sendLocation(m, toAll = false) }
            else pm.remember(m)          // nem megy ki, de a csatlakozó néző azonnal ezt kapja (nem kell a következő mérésre várnia)
        }
        // Energia (PowerMode.kt): pontos módban 1 mp (tartósan állva 3 mp); takarékosban mozgásban 10 mp, tartós állásnál a GPS szünetel.
        // Ritkítás / szüneteltetés csak akkor, ha a telefon fizikailag sem mozog, és nem jött friss mozgásjel.
        val woke = stepEvidence || now <= envWakeUntil || !physicallyStill || movementWake(f.lat, f.lng, raw.speed, raw.acc, f.anchor)
        var want = desiredGpsIntervalMs(ctxP)
        if (isPrecise) { if (want > ACTIVE_GPS_MS && (navigating || woke)) want = ACTIVE_GPS_MS }
        else if (want == PAUSED_GPS_MS && woke) want = ECO_GPS_MS
        restartWithInterval(want)
    }

    /** A motor lezárása. */
    fun shutdown() { stopTracking(); scope.cancel() }
}
