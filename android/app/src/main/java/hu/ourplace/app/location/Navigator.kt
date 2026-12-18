// ══════════════════════════════════════════════════════════════════════════════
// Navigator.kt — Útvonaltervezés és navigáció (alkalmazás-szint)
//
// A tervező állapota (megállók, jármű, kapott útvonalak, kiválasztott változat), és az aktív navigáció: a saját
// pozíció illesztése az útvonalra, a következő manőver és a hátralévő idő, felugró / felolvasott utasítások,
// megérkezés megállónként, letérésnél újratervezés. A szobatársak (bekapcsolt megosztásnál) látják az úticélt, a
// várható érkezést és a még hátralévő útvonalat. Az Activity-től független: zárolt képernyőnél is fut, amíg az
// előtér-szolgáltatás tartja a folyamatot.
//
// Részei:
//   • PlanState / ActiveNav / NavCue – a felület állapota
//   • Voice – hangos bemondás (a telefon felolvasója, magyarul)
//   • Navigator: kedvenc helyek, parkoló, előzmények, bejövő linkek
//   • Navigator: tervező (megállók, tervezés, változat választása)
//   • Navigator: forgalmi infó (a tervezőben felolvasott összefoglaló, navigáció közben TrafficAlert)
//   • Navigator: navigáció (indítás, leállítás, haladás, bemondások, megérkezés, újratervezés, társak)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import hu.ourplace.app.data.Prefs
import hu.ourplace.app.data.fetchRoutes
import hu.ourplace.app.domain.*
import hu.ourplace.app.p2p.PeerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Locale
import java.util.UUID

// ───────── A felület állapota ─────────
/** A tervező: a megállók (a kiindulás mindig a saját helyzet), a kapott útvonalak és a kiválasztott. */
data class PlanState(
    val stops: List<Waypoint> = emptyList(), val routes: List<NavRoute> = emptyList(), val selected: Int = 0,
    val busy: Boolean = false, val error: String? = null, val from: LatLng? = null,
    /** Megjegyzés a tervezésről (pl. tartalék tervezővel készült, teherautó-korlátozások nélkül). */
    val note: String? = null,
    /** A kiválasztott útvonal forgalmi eseményei (null: még nincs adat / ki van kapcsolva); [trafficNote]: forrás, hiba. */
    val traffic: List<RouteIncident>? = null, val trafficNote: String? = null,
)

/** Aktív navigáció. `legStops`: a még hátralévő megállók (az első a következő). */
data class ActiveNav(
    val route: NavRoute, val legStops: List<Waypoint>, val vehicle: Vehicle, val progress: NavProgress? = null,
    val offRoute: Boolean = false, val rerouting: Boolean = false, val arrived: Boolean = false, val startedAt: Long = System.currentTimeMillis(),
    /** Útvonal-betanítás folyik: a letérést nem tervezzük újra, a haladást rögzítjük. */
    val training: Boolean = false,
)

/** A betanítás állapota: a rögzített (megtett) pontok. */
data class TrainState(val points: List<LatLng>, val startedAt: Long)

/** Ajánlat: a főúton haladva újra felhajtható az autópályára, és az gyorsabb lenne (`gainS` másodperccel, `enterM` méterre innen). */
data class ReturnOffer(val gainS: Double, val enterM: Double)

/**
 * Kérdés navigáció közben: kerülő úton folytatod? [why]: az ok röviden („Baleset · M5 · +25 perc”); [gainS]: ennyivel
 * gyorsabb a kerülő (forgalommal együtt). A többi mező az elfogadáshoz kell (útvonal, eseményei, kizárt területek).
 */
class DetourOffer(val why: String, val gainS: Int, internal val route: NavRoute, internal val list: List<RouteIncident>,
                  internal val areas: List<List<LatLng>>, internal val forRoute: NavRoute)

/** Felugró üzenet a navigációból (megérkezés, újratervezés); a manőver-sáv állandó, ez külön jelenik meg. */
data class NavCue(val icon: String, val text: String)

// ───────── Hangos bemondás ─────────
/** A telefon beépített felolvasója magyarul; ha nincs magyar hang, nem szól (a felugró üzenet marad). Rövid hangerő-halkítást kér a zenétől. */
class Voice(private val ctx: Context) {
    private var tts: TextToSpeech? = null
    private var ok = false
    private var pending: String? = null          // az indítás bemondása, ha a felolvasó még töltődik
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus: AudioFocusRequest? = if (Build.VERSION.SDK_INT >= 26) AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build() else null

    /** A beszédmotor előkészítése (magyar hang), ha még nincs. */
    private fun ensure() {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { st ->
            val t = tts ?: return@TextToSpeech
            ok = st == TextToSpeech.SUCCESS && t.setLanguage(Locale("hu", "HU")) >= TextToSpeech.LANG_AVAILABLE
            t.setAudioAttributes(attrs)
            pending?.let { txt -> pending = null; if (ok) { focus?.let { am.requestAudioFocus(it) }; t.speak(txt, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString()) } }
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (t.isSpeaking.not()) focus?.let { am.abandonAudioFocusRequest(it) } }
                @Deprecated("régi API") override fun onError(id: String?) { focus?.let { am.abandonAudioFocusRequest(it) } }
            })
        }
    }
    /** A beszédmotor előmelegítése (az első mondat ne késsen). */
    fun warm() = ensure()
    /** Mondat felolvasása (hangfókusszal; flush: az előzőt megszakítja). */
    fun speak(text: String, flush: Boolean = false) {
        ensure(); val t = tts ?: return
        if (!ok) { pending = text; return }
        focus?.let { am.requestAudioFocus(it) }
        t.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, UUID.randomUUID().toString())
    }
    /** Felolvasás leállítása, hangfókusz elengedése. */
    fun stop() { tts?.stop(); focus?.let { am.abandonAudioFocusRequest(it) } }
    /** A beszédmotor lezárása. */
    fun shutdown() { tts?.shutdown(); tts = null; ok = false }
}

// ───────── Navigator ─────────
class Navigator(
    ctx: Context, private val store: hu.ourplace.app.data.Store, private val engine: SharingEngine, private val peers: () -> PeerManager, private val prefs: StateFlow<Prefs>,
    private val toast: (String, String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val voice = Voice(ctx)
    private val _plan = MutableStateFlow(PlanState())
    val plan: StateFlow<PlanState> = _plan.asStateFlow()
    private val _active = MutableStateFlow<ActiveNav?>(null)
    val active: StateFlow<ActiveNav?> = _active.asStateFlow()
    val cues = MutableSharedFlow<NavCue>(extraBufferCapacity = 8)
    /** Az állandó értesítés szövege navigáció közben (a következő manőver); null, ha nem navigálunk. */
    val notifText = MutableStateFlow<String?>(null)
    /** Az értesítés (és a zárképernyő / AOD) tartalma: piktogram, táv + teendő, részletek; [alert] nő, ha bemondás volt. */
    val navNotif = MutableStateFlow<NavNotif?>(null)
    private var alertSeq = 0

    // ───────── Fix sebességmérők ─────────
    private val cameraFile = java.io.File(ctx.filesDir, "tanitott_kamerak.json")
    private val _learnedCams = MutableStateFlow(runCatching { camerasFromJson(cameraFile.readText()) }.getOrDefault(emptyList()))
    val learnedCameras: StateFlow<List<Camera>> = _learnedCams.asStateFlow()
    /** A tanított sebességmérők mentése fájlba. */
    private fun saveCameras(list: List<Camera>): Boolean = runCatching {
        val tmp = java.io.File(cameraFile.path + ".tmp"); tmp.writeText(camerasToJson(list))
        check(tmp.renameTo(cameraFile)); _learnedCams.value = list
    }.isSuccess

    /** A traffipax-gomb: a mostani helyet és haladási irányt mérőként menti. */
    fun teachCamera() {
        val p = engine.state.value.point
        if (p == null) { toast("warning", "Még nincs helyzet"); return }
        val a = _active.value
        val heading = engine.travelCourse() ?: a?.let { n -> n.progress?.let { routeBearing(n.route, it.snap.seg) } }
        if (saveCameras(addCamera(_learnedCams.value, Camera(p, heading, System.currentTimeMillis())))) {
            engine.logNote("Kamera tanítva itt: ${"%.5f".format(p.lat)}, ${"%.5f".format(p.lng)}")
            cameras.taught(p); toast("success", "Traffipax mentve")
        } else toast("error", "Nem sikerült menteni")
    }
    /** Egy tanított mérő törlése. */
    fun removeCamera(c: Camera) { saveCameras(_learnedCams.value - c) }
    /** A tanított mérők exportja (JSON). */
    fun camerasExport(): String = camerasToJson(_learnedCams.value)

    // ───────── Sebességhatár az útvonalon ─────────
    private val _speedLimit = MutableStateFlow<Int?>(null)
    val speedLimit: StateFlow<Int?> = _speedLimit.asStateFlow()
    private var limitRoute: NavRoute? = null; private var limitSpans: List<SpeedSpan> = emptyList()
    private var limitUntil = 0.0; private var limitNext = 0L; private var limitJob: Job? = null
    /** A sebességhatár-figyelés alaphelyzetbe állítása. */
    private fun resetLimit() { limitJob?.cancel(); limitRoute = null; limitSpans = emptyList(); limitNext = 0; _speedLimit.value = null; overSince = 0L; warned = false }

    // ───────── Sebességhatár-túllépés jelzése ─────────
    /** Ennyivel (km/h) lehet a határ fölött a sebesség jelzés nélkül (GPS-Doppler zaj, tachométer-eltérés). */
    private val OVER_TOLERANCE_KMH = 3.0
    /** Ennyi ideig kell tartósan a határ fölött lenni, hogy egy tüske ne szóljon. */
    private val OVER_HOLD_MS = 3000L
    private var overSince = 0L
    /** Egy túllépésre csak egyszer szól; csak akkor szólhat újra, ha közben a sebesség a határ alá ment. */
    private var warned = false
    /** Túllépés-figyelmeztetés (hang), ha tartósan a határ fölött haladunk. */
    private fun checkSpeedWarn(speedMs: Double?, now: Long) {
        val limit = _speedLimit.value; val mode = prefs.value.speedWarn
        if (limit == null || speedMs == null || mode == "off") { overSince = 0L; return }
        val kmh = speedMs * 3.6
        if (kmh <= limit + OVER_TOLERANCE_KMH) {
            overSince = 0L
            if (kmh <= limit) warned = false            // újra a határ alatt: a következő túllépésnél megint szól
            return
        }
        if (overSince == 0L) overSince = now
        if (now - overSince < OVER_HOLD_MS) return
        if (warned) return
        warned = true
        cues.tryEmit(NavCue("camera", "Túllépted a sebességhatárt ($limit)"))
        // Szöveges jelzés: ha a bemondás ki van kapcsolva, nincs mit felolvasni, ilyenkor hangjelzés szól
        if (mode == "voice" && prefs.value.navVoice) voice.speak("Túllépted a sebességhatárt.")
        else playPlop(scope, 1.5)
    }
    /** A sebességhatár frissítése a haladás szerint (szakaszonként előre letöltve). */
    private fun updateLimit(r: NavRoute, snap: Snap) {
        if (r !== limitRoute) { resetLimit(); limitRoute = r; limitUntil = 0.0 }
        _speedLimit.value = speedLimitAt(limitSpans, snap.along)
        val now = System.currentTimeMillis()
        if (snap.along < limitUntil - 3000 || now < limitNext || limitJob?.isActive == true) return
        limitNext = now + 30_000                                   // a nyilvános szervert nem terheljük sűrűbben
        val from = snap.seg.coerceIn(0, r.points.size - 2)
        var to = from + 1; while (to < r.points.size - 1 && r.cum[to] - r.cum[from] < 25_000) to++
        limitJob = scope.launch {
            try {
                limitSpans = hu.ourplace.app.data.fetchSpeedLimits(r.points.subList(from, to + 1), r.cum[from])
                limitUntil = if (to == r.points.size - 1) Double.MAX_VALUE else r.cum[to]
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
    }

    private val cameras = CameraAlert(scope, { _learnedCams.value },
        onFar = { d ->
            // Kb. 1 km-nél mindig kerek „1 km”; ha a mérő csak közelebbről derül ki (pl. újratervezés után), nem mondunk távolságot
            val km = d >= 800
            engine.logNote("Kamera: távoli jelzés ${d.toInt()} m-nél (${if (km) "1 km" else "távolság nélkül"})"
                + if (prefs.value.navVoice) "" else " · a bemondás ki van kapcsolva")
            cues.tryEmit(NavCue("camera", if (km) "1 km múlva sebességmérés várható" else "Sebességmérés várható"))
            say(if (km) "Egy kilométer múlva sebességmérés várható." else "Sebességmérés várható.")
        },
        onNear = {
            engine.logNote("Kamera: közeli jelzés (≤ 200 m)")
            cues.tryEmit(NavCue("camera", "Sebességmérés"))
            if (prefs.value.navVoice) { playPlop(scope); scope.launch { delay(400); say("Sebességmérés.") } }
        })

    private val traffic = TrafficAlert(scope, { trafficConfig() }, { speech, cue ->
        engine.logNote("Forgalom: $cue")
        cues.tryEmit(NavCue("circle-alert", cue))
        say(speech)
    }, { r, along, list -> _navTraffic.value = r to list; considerDetour(r, along, list) })
    private val _navTraffic = MutableStateFlow<Pair<NavRoute, List<RouteIncident>>?>(null)
    /** Navigáció közben az útvonal forgalmi eseményei (az útvonallal együtt: csak ahhoz érvényesek) – a térkép színezi velük az érintett szakaszokat. */
    val navTraffic: StateFlow<Pair<NavRoute, List<RouteIncident>>?> = _navTraffic.asStateFlow()

    private val rails = RailAlert(scope) {
        engine.logNote("Vasúti átjáró: közeli jelzés (≤ 200 m)")
        cues.tryEmit(NavCue("circle-alert", "Vasúti átjáró következik"))
        if (prefs.value.navVoice) { playPlop(scope); scope.launch { delay(400); say("Vasúti átjáró következik.") } }
    }

    // ───────── Kedvenc helyek, parkoló, előzmények ─────────
    private val _favs = MutableStateFlow(store.loadFavorites())
    val favorites: StateFlow<List<Favorite>> = _favs.asStateFlow()
    private val _visits = MutableStateFlow(store.loadVisits())
    val visits: StateFlow<List<Visit>> = _visits.asStateFlow()
    /** Megosztott / megnyitott link vagy koordináta (Google Maps, Waze, geo:): a felület megnyitja vele a tervezőt. */
    val incoming = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 2)

    /** Kedvenc hely mentése (otthon, munka, csillag…). */
    fun saveFavorite(kind: FavKind, name: String, at: LatLng) {
        _favs.value = setFavorite(_favs.value, Favorite(UUID.randomUUID().toString(), kind, name.take(60), at.lat, at.lng, System.currentTimeMillis()))
        store.saveFavorites(_favs.value)
    }
    /** Kedvenc törlése. */
    fun removeFavorite(id: String) { _favs.value = removeFavorite(_favs.value, id); store.saveFavorites(_favs.value) }
    /** A mostani helyzet mentése parkolóként (az autóhoz vissza lehet navigálni). */
    fun parkHere(): Boolean {
        val p = engine.state.value.point ?: return false
        val t = java.text.SimpleDateFormat("HH:mm", Locale("hu")).format(java.util.Date())
        saveFavorite(FavKind.PARKING, "Parkoló ($t)", p); return true
    }
    /** A gyakori hely mentését felajánlottuk: többet nem kérdezzük. */
    fun markOffered(v: Visit) { _visits.value = _visits.value.map { if (distanceMeters(it.pos, v.pos) < 1.0) it.copy(offered = true) else it }; store.saveVisits(_visits.value) }
    /** Az előzmények törlése. */
    fun clearVisits() { _visits.value = emptyList(); store.saveVisits(emptyList()) }
    /** Egy előzmény törlése. */
    fun removeVisit(v: Visit) { _visits.value = _visits.value.filterNot { distanceMeters(it.pos, v.pos) < 1.0 }; store.saveVisits(_visits.value) }
    /** Az úticélok előzményekbe írása. */
    private fun recordStops(stops: List<Waypoint>) {
        val now = System.currentTimeMillis(); var v = _visits.value
        for (w in stops) if (!w.name.startsWith("Parkoló")) v = recordVisit(v, w.name, w.at, now)
        _visits.value = v; store.saveVisits(v)
    }

    // A tervezés járműve csak az adott tervezésre szól (nem kerül a tartós beállításba): a tervező megnyitásakor mindig az
    // alapértelmezett (autó) áll vissza, így egy korábban gyalogosan felejtett választás nem viszi kisutakra az autópályán.
    private val _vehicle = MutableStateFlow(Vehicle.of(prefs.value.vehicle))
    val planVehicle: StateFlow<Vehicle> = _vehicle.asStateFlow()
    /** A tervezés beállításai (jármű, fizetős utak, teherautó, autópálya kerülése). */
    fun options() = prefs.value.let { RouteOptions(_vehicle.value, it.avoidTolls, it.truck, avoidHighways = avoidMotorway,
        avoidAreas = if (_active.value != null) detourAreas else emptyList()) }

    /** A térképen látszó (aktív vagy tervezett) útvonal fix mérői – kamera-piktogrammal jelölve (csak autóval / teherautóval). */
    private val routeCams = RouteCameraMarks(scope, _learnedCams,
        combine(_active, _plan, _vehicle) { a, p, v ->
            val veh = a?.vehicle ?: v
            if (veh != Vehicle.CAR && veh != Vehicle.TRUCK) null else a?.route ?: p.routes.getOrNull(p.selected)
        })
    val routeCameras: StateFlow<List<RouteCamera>> = routeCams.marks
    init { scope.launch { routeCams.marks.drop(1).collect { engine.logNote("Kamera-jelölés az útvonalon: ${it.size} db") } } }
    /** A tervezőben választott jármű (csak erre a tervezésre); a kapott útvonalak újratervezése. */
    fun setVehicle(v: Vehicle) { _vehicle.value = v; replan() }
    /** A tervező megnyitása: üres tervezőnél (új tervezés) a jármű az alapértelmezettre (autó) áll vissza. Meglévő tervet nem bántunk:
     *  a már megadott megállókkal készült terv (kerékpár, teherautó, gyalog) a járművével marad, nincs automatikus újraszámolás autóval. */
    fun openPlanner() {
        if (_plan.value.stops.isNotEmpty()) return
        _vehicle.value = Vehicle.of(prefs.value.vehicle)
    }

    // ───────── Letérés az autópályáról: autópálya nélkül tovább, visszatérés csak ha megéri ─────────
    // Ha az autópályáról lehajtunk (dugó, baleset, útlezárás), az újratervezés nem viszi vissza a pályára, hanem főutakon vezet tovább.
    // Közben (legfeljebb kétszer, legalább 2 km-enként ellenőrizve) megnézzük, hogy az előttünk lévő útról felhajtva az autópálya
    // jelentősen gyorsabb-e; csak ha igen, kérdezzük meg, hogy visszamegyünk-e. Ha nem gyorsabb, soha nem kérdezünk.
    private var avoidMotorway = false
    private var offerAsks = 0; private var offerNotBefore = 0L; private var offerCheckPos: LatLng? = null; private var offerJob: Job? = null
    private val _offer = MutableStateFlow<ReturnOffer?>(null)
    val returnOffer: StateFlow<ReturnOffer?> = _offer.asStateFlow()
    /** Az autópálya-elkerülési ajánlat alaphelyzete. */
    private fun resetOffer() { avoidMotorway = false; offerAsks = 0; offerNotBefore = 0; offerCheckPos = null; offerJob?.cancel(); offerJob = null; _offer.value = null }
    /** Autópálya-e a manőver útja (M-es útszám). */
    private fun isMotorwayRef(m: Maneuver) = m.ref?.startsWith("M") == true

    /** Az utolsó illesztéskor autópályán voltunk-e (az aktuális manőver szakasza M-es útszámú). */
    private fun wasOnMotorway(a: ActiveNav): Boolean {
        val pr = a.progress ?: return false
        val cur = ((pr.next ?: a.route.maneuvers.size) - 1).coerceAtLeast(0)
        return a.route.maneuvers.getOrNull(cur)?.let { isMotorwayRef(it) } == true
    }

    /** Ha autópályán dugó / lassulás van, gyorsabb elkerülő út felajánlása. */
    private fun maybeOfferMotorway(a: ActiveNav, p: LatLng, now: Long) {
        if (!avoidMotorway || a.training || _offer.value != null || offerJob?.isActive == true || offerAsks >= 2 || now < offerNotBefore) return
        val last = offerCheckPos
        if (last != null && distanceMeters(last, p) < 2000.0) return
        val heading = engine.travelCourse() ?: return
        offerCheckPos = p
        val rawRem = lastRaw ?: return
        val stops = listOf(p) + a.legStops.map { it.at }
        offerJob = scope.launch {
            // Normál (autópályás) terv az előttünk lévő útról: csak a haladási irányba, a mostani úttal összevetve
            val rs = runCatching { fetchRoutes(stops, options().copy(avoidHighways = false), alternates = 0, heading = heading, preferShorter = false) }.getOrNull()?.firstOrNull() ?: return@launch
            val cur = _active.value ?: return@launch
            if (cur.route !== a.route || !avoidMotorway || cur.arrived || cur.rerouting) return@launch
            val mi = rs.maneuvers.indexOfFirst { isMotorwayRef(it) && it.lengthM > 2000 }
            if (mi < 0) return@launch
            val enterM = rs.mStart[mi]; val gain = (lastRaw ?: rawRem) - rs.timeS
            if (enterM > 15_000 || gain < 240 || rs.timeS > (lastRaw ?: rawRem) * 0.88) return@launch    // csak ha tényleg és jóval gyorsabb
            offerAsks++
            val offer = ReturnOffer(gain, enterM); _offer.value = offer
            val min = Math.round(gain / 60).toInt()
            cues.tryEmit(NavCue("route", "Autópálya: $min perccel gyorsabb")); say("Visszamenjek az autópályára? Körülbelül $min perccel gyorsabb lenne.")
            delay(45_000)
            if (_offer.value === offer) { _offer.value = null; offerNotBefore = System.currentTimeMillis() + 180_000 }
        }
    }
    /** „Igen”: újra a normál (autópályás) tervezés, az új útvonal a haladási irányba. */
    fun acceptReturn() {
        if (_offer.value == null) return
        _offer.value = null; avoidMotorway = false
        engine.state.value.point?.let { reroute(it) }
    }
    /** „Nem”: marad az autópálya nélküli út; legközelebb legkorábban 3 perc múlva (és legfeljebb még egyszer) kérdezünk. */
    fun declineReturn() { _offer.value = null; offerNotBefore = System.currentTimeMillis() + 180_000 }

    // ───────── Útvonal betanítása ─────────
    private val _trained = MutableStateFlow(store.loadTrained())
    /** A mentett betanított útvonalak (legfrissebb elöl). */
    val trained: StateFlow<List<TrainedRoute>> = _trained.asStateFlow()
    private val _train = MutableStateFlow<TrainState?>(null)
    val training: StateFlow<TrainState?> = _train.asStateFlow()
    private var trainPlanned: NavRoute? = null; private var trainDest: Waypoint? = null; private var trainVeh: Vehicle = Vehicle.CAR

    /** A gomb: navigáció közben elindítja / befejezi a betanítást. */
    fun toggleTraining() { if (_train.value != null) finishTraining() else startTraining() }

    /** Útvonal-tanítás indítása (a ténylegesen megtett út rögzítése). */
    private fun startTraining() {
        val a = _active.value
        if (a == null || a.arrived) { toast("warning", "Előbb indíts navigációt"); return }
        val dest = a.legStops.lastOrNull() ?: return
        trainPlanned = a.route; trainDest = dest; trainVeh = a.vehicle
        _train.value = TrainState(listOfNotNull(engine.state.value.point), System.currentTimeMillis())
        _active.update { it?.copy(training = true) }
        toast("info", "Betanítás elindult")
    }

    /** A betanítás vége: a megtett út, az eredeti terv és az úticél mentése (a navigáció leállásakor / megérkezéskor is). */
    fun finishTraining() {
        val t = _train.value ?: return
        _train.value = null; _active.update { it?.copy(training = false) }
        val r = trainPlanned; val dest = trainDest; trainPlanned = null; trainDest = null
        if (r == null || dest == null) return
        val len = pathLengthM(t.points)
        if (t.points.size < 3 || len < 150) { toast("warning", "Túl rövid, nem mentve"); return }
        val from = locateOnRoute(r, t.points.first(), null).seg; val to = locateOnRoute(r, t.points.last(), null).seg
        val now = System.currentTimeMillis()
        val tr = TrainedRoute(UUID.randomUUID().toString(), now, dest.name, dest.at, trainVeh.key, r.points, r.timeS, r.lengthM,
            t.points, len, (now - t.startedAt) / 1000.0, from, to)
        _trained.value = (listOf(tr) + _trained.value).take(MAX_TRAINED); store.saveTrained(_trained.value)
        toast("success", "Útvonal betanítva: ${dest.name}")
    }
    /** Egy betanított útvonal törlése. */
    fun removeTrained(id: String) { _trained.value = _trained.value.filterNot { it.id == id }; store.saveTrained(_trained.value) }
    /** Minden betanított útvonal törlése. */
    fun clearTrained() { _trained.value = emptyList(); store.saveTrained(emptyList()) }
    /** Tanítás közben a pontok rögzítése. */
    private fun recordTraining(p: LatLng, acc: Double?) {
        val t = _train.value ?: return
        if (acc != null && acc > 60.0) return
        val last = t.points.lastOrNull()
        if (last == null || distanceMeters(last, p) >= 8.0) _train.value = t.copy(points = t.points + p)
    }

    /**
     * A betanított szakaszok a tervben: ha a tervezett út áthalad egy betanított szakasz kezdetén (ugyanaz az úticél és jármű),
     * a betanított úton át is számolunk; ez kerül előre („Betanított”), a tervező eredeti útja pedig alternatíva marad (visszaválthatsz).
     */
    private suspend fun applyTrained(routes: List<NavRoute>, me: LatLng, st: List<Waypoint>): List<NavRoute> {
        if (_trained.value.isEmpty() || routes.isEmpty() || st.isEmpty()) return routes
        val o = options(); val base = routes.first()
        val ms = matchTrained(_trained.value, base, st.last().at, o.vehicle.key)
        if (ms.isEmpty()) return applyCorridor(routes, me, st)
        val cap = (19 - (1 + st.size)).coerceAtLeast(0)                       // a tervező legfeljebb 20 pontot fogad el
        val use = ms.take((cap / 2).coerceAtLeast(0)); if (use.isEmpty()) return routes
        val per = maxOf(2, cap / use.size)
        val groups = use.map { m ->
            val leg = base.legEnds.indexOfFirst { base.cum[it] >= m.along - 1 }.coerceAtLeast(0)
            ViaGroup(leg + 1, sampleVia(m.t.driven, per))
        }.filter { it.pts.size >= 2 }
        if (groups.isEmpty()) return routes
        val tr = hu.ourplace.app.data.fetchTrainedRoute(listOf(me) + st.map { it.at }, o, groups) ?: return routes
        if (tr.timeS > base.timeS * 1.8 + 600) return routes                   // értelmetlenül hosszú kerülő: nem ajánljuk
        if (kotlin.math.abs(tr.lengthM - base.lengthM) < 100 && kotlin.math.abs(tr.timeS - base.timeS) < 30) return routes   // ugyanaz az út
        return listOf(tr) + routes
    }

    /** Más úticélhoz vagy ellenkező irányban mért szakasz: ha a mérés szerint gyorsabb, az a javasolt, különben alternatíva. */
    private suspend fun applyCorridor(routes: List<NavRoute>, me: LatLng, st: List<Waypoint>): List<NavRoute> {
        val o = options(); val base = routes.first()
        val c = matchCorridor(_trained.value, base, o.vehicle.key) ?: return routes
        if (c.savedS < -300) return routes                       // 5 percnél többel lassabb: nem érdemes felkínálni
        val leg = base.legEnds.indexOfFirst { base.cum[it] >= c.along - 1 }.coerceAtLeast(0)
        val group = ViaGroup(leg + 1, sampleVia(c.path, minOf(8, 19 - (1 + st.size))))
        if (group.pts.size < 2) return routes
        val tr = hu.ourplace.app.data.fetchTrainedRoute(listOf(me) + st.map { it.at }, o, listOf(group)) ?: return routes
        // Ha a tervező kerülővel (pl. visszafordulással) tudja csak bejárni, elvetjük
        if (tr.lengthM > base.lengthM + 2000) return routes
        val km = (base.lengthM - tr.lengthM) / 1000
        val min = Math.round(c.savedS / 60)
        return when {
            c.savedS >= 60 -> listOf(tr.withEngine("Mérted: kb. $min perccel gyorsabb")) + routes
            km >= 3 -> routes + tr.withEngine("Mérted: ${Math.round(km)} km-rel rövidebb")
            else -> routes
        }
    }

    // ───────── Tervező ─────────
    fun addStop(name: String, at: LatLng) {
        _plan.update { it.copy(stops = (it.stops + Waypoint(UUID.randomUUID().toString(), name, at.lat, at.lng)).take(10), routes = emptyList(), selected = 0, error = null) }
        replan()
    }
    /** Megálló törlése a tervből. */
    fun removeStop(id: String) { _plan.update { it.copy(stops = it.stops.filterNot { s -> s.id == id }, routes = emptyList(), selected = 0, error = null) }; replan() }
    /** Megálló áthelyezése a sorrendben. */
    fun moveStop(from: Int, to: Int) {
        val st = _plan.value.stops; if (from !in st.indices || to !in st.indices || from == to) return
        _plan.update { it.copy(stops = st.toMutableList().apply { add(to, removeAt(from)) }, routes = emptyList(), selected = 0) }
        replan()
    }
    /** A terv törlése. */
    fun clearPlan() { planJob?.cancel(); trafficJob?.cancel(); _plan.value = PlanState() }
    /** Útvonal-változat kiválasztása. */
    fun selectRoute(i: Int) {
        if (i !in _plan.value.routes.indices || i == _plan.value.selected) return
        _plan.update { it.copy(selected = i, traffic = null, trafficNote = null) }
        planTraffic()
    }

    // ───────── Forgalmi infó a tervezőben ─────────
    /** Az útvonalak forgalmi eseményei (azonosság szerint; egy tervezésen belül nem kérdezünk kétszer ugyanarra). */
    private val trafficCache = java.util.IdentityHashMap<NavRoute, List<RouteIncident>>()
    /** Melyik útvonal összefoglalója hangzott el utoljára (ugyanazt nem mondjuk el kétszer egymás után). */
    private var trafficSaidFor: NavRoute? = null
    private var trafficJob: Job? = null

    /** A forgalmi források (null: ki van kapcsolva, vagy nincs se TomTom-kulcs, se Útinform-cím). */
    private fun trafficConfig(): hu.ourplace.app.data.TrafficConfig? {
        val p = prefs.value
        if (!p.traffic) return null
        val key = p.tomtomKey.trim().ifBlank { hu.ourplace.app.BuildConfig.TOMTOM_KEY }
        val nap = p.napUrl.trim().ifBlank { hu.ourplace.app.BuildConfig.NAP_URL }
        if (key.isBlank() && nap.isBlank()) return null
        return hu.ourplace.app.data.TrafficConfig(key, nap, p.napUser.trim(), p.napPass)
    }

    /**
     * A kiválasztott útvonal forgalmi eseményei (autóval, teherautóval), és indulás előtt felolvasott összefoglaló
     * („Az útvonalon 2 forgalmi esemény van…”), hogy aszerint választhassunk változatot. Az első 400 km-t nézzük.
     */
    private fun planTraffic() {
        trafficJob?.cancel()
        val p = _plan.value; val r = p.routes.getOrNull(p.selected) ?: return
        val veh = options().vehicle
        if (veh != Vehicle.CAR && veh != Vehicle.TRUCK) return
        val cfg = trafficConfig() ?: return
        trafficCache[r]?.let { known -> _plan.update { if (it.routes.getOrNull(it.selected) === r) it.copy(traffic = known) else it }; sayTraffic(r, known); return }
        trafficJob = scope.launch {
            try {
                val res = hu.ourplace.app.data.fetchTraffic(cfg, hu.ourplace.app.data.routeBoxes(r, 0.0, 400_000.0))
                val list = withContext(Dispatchers.Default) { incidentsOnRoute(r, res.events) }
                trafficCache[r] = list
                val note = listOfNotNull(res.source.takeIf { it.isNotBlank() }, res.note).joinToString(" · ").ifBlank { null }
                _plan.update { if (it.routes.getOrNull(it.selected) === r) it.copy(traffic = list, trafficNote = note) else it }
                // Jelentős késésnél elkerülőt keresünk; ha (forgalommal együtt) érdemben gyorsabb, az lesz a javasolt
                val from = p.from
                val det = if (from != null && aheadImpactS(list, -1.0) >= DETOUR_MIN_IMPACT_S)
                    findDetour(listOf(from) + p.stops.map { it.at }, r, list, 0.0, r.timeS, null, cfg) else null
                if (det != null && _plan.value.routes.getOrNull(_plan.value.selected) === r) {
                    val (alt, altList, gain) = det
                    trafficCache[alt] = altList
                    _plan.update { it.copy(routes = listOf(alt) + it.routes, selected = 0, traffic = altList, trafficNote = note) }
                    trafficSaidFor = alt
                    if (prefs.value.navVoice) voice.speak(trafficSummary(list) + " Elkerülő útvonalat javaslok, körülbelül ${Math.round(gain / 60.0)} perccel gyorsabb.", flush = true)
                    return@launch
                }
                sayTraffic(r, list, if (det == null && aheadImpactS(list, -1.0) >= 600) " Gyorsabb kerülőút nincs." else "")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _plan.update { if (it.routes.getOrNull(it.selected) === r) it.copy(trafficNote = "Forgalmi infó nem elérhető" + (e.message?.let { m -> ": $m" } ?: "")) else it }
            }
        }
    }

    /** Az összefoglaló felolvasása (csak a tervezőben, navigáció nélkül; ugyanarra az útvonalra egyszer); [extra]: hozzáfűzött mondat. */
    private fun sayTraffic(r: NavRoute, list: List<RouteIncident>, extra: String = "") {
        if (_active.value != null || trafficSaidFor === r) return
        trafficSaidFor = r
        if (prefs.value.navVoice) voice.speak(trafficSummary(list) + extra, flush = true)
    }

    // ───────── Elkerülő (forgalmi esemény miatt) ─────────
    /** A navigáció alatt kizárt területek (az elkerülő tervezésekor): letérés utáni újratervezés se vigyen vissza a dugóba. */
    private var detourAreas: List<List<LatLng>> = emptyList()
    /** Az elkerülők kizárt területei útvonalanként (a tervezőben kapott elkerülő indításakor átvesszük). */
    private val detourOf = java.util.IdentityHashMap<NavRoute, List<List<LatLng>>>()
    private var lastDetourCheck = 0L
    private var detourJob: Job? = null

    /**
     * Elkerülő keresése: a jelentős (legalább 5 perces, vagy útlezárás) események elejét kizárjuk, és újratervezünk a
     * [stops] pontokon át. Az elkerülő idejéhez a saját eseményeit is hozzáadjuk (külön lekérdezés), és csak akkor
     * fogadjuk el, ha a forgalommal együtt is érdemben gyorsabb ([detourGain]): (útvonal, eseményei, nyereség mp) vagy null.
     * [curS]: az eredeti út hátralévő ideje forgalom nélkül; [along]: ennyit tettünk meg rajta.
     */
    private suspend fun findDetour(stops: List<LatLng>, r: NavRoute, list: List<RouteIncident>, along: Double, curS: Double, heading: Double?,
                                   cfg: hu.ourplace.app.data.TrafficConfig): Triple<NavRoute, List<RouteIncident>, Int>? = runCatching {
        val bad = list.filter { it.from > along + 300 && impactS(it.ev) >= DETOUR_MIN_IMPACT_S / 2 }
            .sortedByDescending { impactS(it.ev) }.take(3)
        if (bad.isEmpty()) return null
        val areas = (detourAreas + bad.map { avoidPolygon(r, it) }.filter { it.size >= 4 }).takeLast(6)
        val o = options().copy(avoidAreas = areas)
        val alt = fetchRoutes(stops, o, alternates = 0, heading = heading, preferShorter = false).firstOrNull { it.engine == "Valhalla" } ?: return null
        val res = hu.ourplace.app.data.fetchTraffic(cfg, hu.ourplace.app.data.routeBoxes(alt, 0.0, 400_000.0))
        val altList = withContext(Dispatchers.Default) { incidentsOnRoute(alt, res.events) }
        val gain = detourGain(curS + aheadImpactS(list, along), alt.timeS + aheadImpactS(altList, -1.0)) ?: return null
        Triple(alt.withEngine("Elkerülő"), altList, gain).also { detourOf[it.first] = areas }
    }.getOrElse { e -> if (e is CancellationException) throw e; null }

    /**
     * Navigáció közben, minden forgalmi frissítés után: ha előttünk jelentős késés van, elkerülőt keresünk, és ha
     * forgalommal együtt is érdemben gyorsabb, megkérdezzük (hangon és kártyán): kerülő úton folytatod? Legfeljebb 4 percenként.
     */
    private fun considerDetour(r: NavRoute, along: Double, list: List<RouteIncident>) {
        val a = _active.value ?: return
        if (a.route !== r || a.training || a.rerouting || a.arrived) return
        if (aheadImpactS(list, along + 300) < DETOUR_MIN_IMPACT_S) return
        val now = System.currentTimeMillis()
        if (now - lastDetourCheck < 4 * 60_000 || detourJob?.isActive == true) return
        lastDetourCheck = now
        val cfg = trafficConfig() ?: return
        val me = engine.state.value.point ?: return
        val curS = a.progress?.remainingS ?: return
        detourJob = scope.launch {
            val det = findDetour(listOf(me) + a.legStops.map { it.at }, r, list, along, curS, engine.travelCourse(), cfg) ?: return@launch
            val cur = _active.value ?: return@launch
            if (cur.route !== r || cur.rerouting || _detour.value != null) return@launch
            val (alt, altList, gain) = det
            // Elutasítás után 10 percig csak akkor kérdezünk újra, ha a kerülő legalább másfélszer annyit hoz
            if (System.currentTimeMillis() < detourQuietUntil && gain < detourDeclinedGain * 1.5) return@launch
            val worst = list.filter { it.from > along }.maxByOrNull { impactS(it.ev) }
            val min = Math.round(gain / 60.0)
            val offer = DetourOffer(worst?.let { incidentCue(it, it.from - along) } ?: "Forgalmi esemény", gain, alt, altList, detourOf[alt] ?: emptyList(), r)
            _detour.value = offer
            val why = worst?.let { incidentPhrase(it, it.from - along) + " " } ?: ""
            engine.logNote("Forgalom: kerülő ajánlat, −$min perc")
            say(why + "Kerülő úton körülbelül $min perccel gyorsabb. Szeretné kerülő úton folytatni?", flush = true)
            // Válasz nélkül marad az eredeti út (a következő frissítéskor újra mérlegelünk)
            delay(60_000)
            if (_detour.value === offer) _detour.value = null
        }
    }

    private val _detour = MutableStateFlow<DetourOffer?>(null)
    /** A nyitott kérdés: kerülő úton folytatod? (null: nincs) */
    val detourOffer: StateFlow<DetourOffer?> = _detour.asStateFlow()
    private var detourQuietUntil = 0L; private var detourDeclinedGain = 0

    /** „Igen”: átváltás a kerülőre (a dugós szakaszok a navigáció végéig kizárva maradnak). */
    fun acceptDetour() {
        val o = _detour.value ?: return
        _detour.value = null
        val cur = _active.value ?: return
        detourAreas = o.areas
        if (cur.route !== o.forRoute) { engine.state.value.point?.let { reroute(it) }; return }   // közben újraterveztünk: a kizárással tervezünk újra
        _active.value = cur.copy(route = o.route, offRoute = false, progress = null)
        hint = null; speechFor = -1; spoken.clear(); preset = -1; offSince = 0
        traffic.seed(o.route, o.list); _navTraffic.value = o.route to o.list
        cues.tryEmit(NavCue("route", "Kerülő úton tovább"))
        say("Rendben, kerülő úton folytatjuk.", flush = true)
        sendPeers(true)
    }

    /** „Nem”: marad az eredeti út; 10 percig csak lényegesen nagyobb nyereségnél kérdezünk újra. */
    fun declineDetour() {
        val o = _detour.value ?: return
        _detour.value = null
        detourQuietUntil = System.currentTimeMillis() + 10 * 60_000; detourDeclinedGain = o.gainS
        say("Rendben, maradunk az útvonalon.", flush = true)
    }

    private var planJob: Job? = null
    /** Újratervezés (a beállítások vagy a megállók változtak). Kiindulás: a saját pillanatnyi helyzet. */
    fun replan() {
        planJob?.cancel()
        val st = _plan.value.stops
        if (st.isEmpty()) { _plan.update { it.copy(routes = emptyList(), busy = false, error = null) }; return }
        val me = engine.state.value.point
        if (me == null) { _plan.update { it.copy(routes = emptyList(), busy = false, error = "Kapcsold be a helymeghatározást") }; return }
        _plan.update { it.copy(busy = true, error = null) }
        planJob = scope.launch {
            delay(250)                                    // gyors egymás utáni változásoknál csak egyszer kérdezünk
            runCatching { applyTrained(fetchRoutes(listOf(me) + st.map { it.at }, options(), alternates = 2), me, st) }
                .onSuccess { r -> trafficCache.clear(); detourOf.clear(); _plan.update { it.copy(routes = r, selected = 0, busy = false, from = me, note = hu.ourplace.app.data.fallbackNote, traffic = null, trafficNote = null) }; planTraffic() }
                .onFailure { e -> if (e !is CancellationException) _plan.update { it.copy(routes = emptyList(), busy = false, error = e.message ?: "Hiba az útvonaltervezésnél.") } }
        }
    }

    // ───────── Navigáció ─────────
    private var watch: Job? = null
    private var hint: Int? = null
    /** A bemondás melyik manőverhez tart, és ott mely szakaszok hangzottak már el (Speech.kt: Stage). */
    private var speechFor = -1; private val spoken = mutableSetOf<Stage>(); private var preset = -1
    private var lastRoadSaid: String? = null
    private var offSince = 0L; private var lastReroute = 0L; private var lastPeerSend = 0L
    private var lastNotifKey = ""

    /** Navigáció indítása a kiválasztott útvonalon. */
    fun start() {
        val p = _plan.value; val r = p.routes.getOrNull(p.selected) ?: return
        val veh = options().vehicle
        _active.value = ActiveNav(r, p.stops, veh)
        recordStops(p.stops)
        hint = null; speechFor = -1; spoken.clear(); preset = -1; lastRoadSaid = null; offSince = 0; lastReroute = 0; lastPeerSend = 0; lastNotifKey = ""
        paceActual = 0.0; paceSim = 0.0; lastRaw = null; lastRawRoute = null
        resetOffer()
        cameras.reset(); rails.reset()
        traffic.reset(); _navTraffic.value = trafficCache[r]?.let { traffic.seed(r, it); r to it }
        trafficJob?.cancel()
        detourAreas = detourOf[r] ?: emptyList(); lastDetourCheck = 0; detourJob?.cancel(); _detour.value = null; detourQuietUntil = 0; detourDeclinedGain = 0
        resetLimit()
        engine.setNavigating(true)
        if (prefs.value.navVoice) voice.warm()
        // az első bemondás („Haladjon tovább a … utcán, majd …”) az első helyzettel jön
        sendPeers(true)
        watch?.cancel()
        watch = scope.launch { engine.state.mapNotNull { s -> s.point?.let { Triple(it, s.acc, s.speed) } }.distinctUntilChanged().collect { (p, acc, sp) -> onPosition(p, acc, sp) } }
    }

    /** Navigáció leállítása (silent: hangbemondás nélkül). */
    fun stop(silent: Boolean = false) {
        watch?.cancel(); watch = null
        // A folytatás (újraindulás után) már bekapcsolta a pontos helymeghatározást: ha még el sem indult, azt is vissza kell venni,
        // különben az 1 mp-es GPS bekapcsolva maradna
        val resuming = resumeJob?.isActive == true
        resumeJob?.cancel()
        finishTraining(); resetOffer()
        if (_active.value == null) { if (resuming) engine.setNavigating(false); return }
        _active.value = null; notifText.value = null; navNotif.value = null
        traffic.reset(); _navTraffic.value = null; detourJob?.cancel(); detourAreas = emptyList(); _detour.value = null
        resetLimit()
        engine.setNavigating(false)
        voice.stop()
        peers().sendNav(null)
        if (!silent) cues.tryEmit(NavCue("x", "Navigáció leállítva"))
    }

    /** Felolvasás, ha a hangos navigáció be van kapcsolva. */
    private fun say(text: String, flush: Boolean = false) { if (prefs.value.navVoice) voice.speak(text, flush) }

    /** Új helyzet navigáció közben: illesztés az útra, haladás, bemondások, letérés, újratervezés, megérkezés. */
    private fun onPosition(p: LatLng, acc: Double?, speed: Double?) {
        val a = _active.value ?: return
        recordTraining(p, acc)
        if (a.arrived || a.rerouting) return
        val r = a.route
        val snap = locateOnRoute(r, p, hint); hint = snap.seg
        val now = System.currentTimeMillis()
        // ── Letérés → újratervezés (két egymást követő, 6 mp-nél régebbi eltérés után; legfeljebb 12 mp-enként) ──
        val limit = offRouteLimit(acc, speed)
        if (snap.off <= limit && a.vehicle == Vehicle.CAR) updateLimit(r, snap) else _speedLimit.value = null
        checkSpeedWarn(speed, now)
        if (snap.off > limit) {
            if (offSince == 0L) offSince = now
            _active.value = a.copy(offRoute = true)
            if (a.training) return                       // betanítás: nem tervezünk újra, a saját utat rögzítjük
            if (now - offSince > 6000 && now - lastReroute > 12_000) {
                // Az autópályáról való lehajtás (nem gyors úton megyünk már): autópálya nélkül tervezünk tovább, és csak később, ha megéri, kérdezünk vissza
                if (!avoidMotorway && wasOnMotorway(a) && (speed ?: 0.0) < 27.0 && a.route.hasHighway) {
                    avoidMotorway = true; offerCheckPos = p; offerNotBefore = now + 90_000
                    cues.tryEmit(NavCue("route", "Autópálya nélkül tovább"))
                }
                reroute(p); return
            }
            // Zsebben a pontatlanabb fix könnyen „letérésnek” látszik: közeli eltérésnél a bemondások nem maradnak ki
            if (snap.off > 150) return
        } else offSince = 0
        val pr = calibrate(r, progressOn(r, snap), now)
        if (snap.off <= limit && (a.vehicle == Vehicle.CAR || a.vehicle == Vehicle.TRUCK)) { cameras.update(r, snap.along); rails.update(r, snap.along); traffic.update(r, snap.along, speed ?: 0.0) }
        if (snap.off <= limit) maybeOfferMotorway(a, p, now)
        // ── Megérkezés megállóhoz / úticélhoz ──
        // A még hátralévő megállók az útvonal utolsó szakaszai: az aktuális szakasz indexe ebből adódik
        val legNow = r.legEnds.size - a.legStops.size
        if (pr.leg > legNow && a.legStops.size > 1) {
            // egy köztes megálló kimaradt (nem mentünk elég közel): a lista ugrik
            _active.value = a.copy(legStops = a.legStops.drop((pr.leg - legNow).coerceAtMost(a.legStops.size - 1)), progress = pr, offRoute = false)
            return
        }
        val arriveM = maxOf(25.0, minOf(60.0, acc ?: 25.0))
        if (pr.leg == legNow && pr.legRemainingM < arriveM) {
            val leg = a.legStops.firstOrNull()
            if (a.legStops.size <= 1) {
                finishTraining()
                _active.value = a.copy(progress = pr, arrived = true, offRoute = false, training = false)
                engine.arrived()
                val side = arrivalSide(r, leg?.at)
                val sideText: String? = when (side) { 1 -> "jobb oldalon"; -1 -> "bal oldalon"; else -> null }
                val msg = "Megérkeztél" + (leg?.let { ": ${it.name}" } ?: "") + (sideText?.let { " ($it)" } ?: "")
                val who = leg?.name?.takeIf { n -> n.isNotBlank() }?.let { n -> cap(article(n)) + " " + n } ?: "Az úti cél"
                val sideSpeech = if (sideText != null) " $who $sideText található." else ""
                say("Megérkezett az úti célhoz.$sideSpeech"); cues.tryEmit(NavCue("flag", msg)); notifText.value = msg
                navNotif.value = NavNotif("Megérkeztél", leg?.name, "flag", 0, ++alertSeq)
                peers().sendNav(null)
                scope.launch { delay(8000); if (_active.value?.arrived == true) stop(silent = true) }
                return
            }
            if (leg != null) {
                // köztes megálló: a következő szakasz indul (az útvonal ugyanaz, a megállólista rövidül)
                _active.value = a.copy(legStops = a.legStops.drop(1), progress = pr, offRoute = false)
                say("Megérkezett: ${leg.name}. Folytatjuk a következő megállóhoz."); cues.tryEmit(NavCue("flag", "Megálló: ${leg.name}"))
                return
            }
        }
        _active.value = a.copy(progress = pr, offRoute = snap.off > limit)
        // ── Bemondások: „Haladjon tovább …, majd …”, előre jelzés (3 km / 1 km / pár száz méter), a manőver pontján rövid felszólítás ──
        val ni = pr.next
        if (ni != null) {
            val m = r.maneuvers[ni]
            speak(a, r, pr, ni, speed ?: 0.0)
            // Az értesítés szövege: manőverenként és nagyobb távolság-lépcsőnként frissül (nem méterenként)
            val bucket = when { pr.distToNext > 2000 -> (pr.distToNext / 1000).toInt() * 1000; pr.distToNext > 500 -> (pr.distToNext / 250).toInt() * 250; else -> (pr.distToNext / 50).toInt() * 50 }
            val key = "$ni/$bucket"
            // Az értesítésben is a rövid táblaszöveg (nem a tervező hosszú mondata)
            if (key != lastNotifKey) {
                lastNotifKey = key
                val (main, sub) = bannerText(m, r.maneuvers.getOrNull(ni - 1))
                notifText.value = "${fmtDist(pr.distToNext)} · $main"
                navNotif.value = NavNotif("${fmtDist(pr.distToNext)} · $main", sub, maneuverIcon(m.type), if (m.type == 26) m.exitCount else 0, navNotif.value?.alert ?: alertSeq)
            }
        }
        if (now - lastPeerSend > 60_000) sendPeers(false)
    }

    // ───────── Érkezési idő: a tervező becslése a saját tempóhoz igazítva ─────────
    // A tervező (Valhalla) élő forgalom nélkül, a megengedett sebességgel számol. Navigáció közben a ténylegesen megtett út
    // idejét (valós idő) a tervezett idejéhez mérjük, és a hátralévő időt ezzel az aránnyal skálázzuk (0,6–1,5 közé szorítva).
    // A mérés a navigáció elején a tervezett idő felé húz (PACE_PRIOR_S), hogy az első percek ne ugráltassák a becslést;
    // újratervezésnél a mérés folytatódik.
    private var paceActual = 0.0; private var paceSim = 0.0
    private var lastRaw: Double? = null; private var lastRawAt = 0L; private var lastRawRoute: NavRoute? = null
    private val PACE_PRIOR_S = 240.0
    /** A saját tempó aránya a tervezetthez (az érkezési idő pontosításához). */
    private fun pace() = ((paceActual + PACE_PRIOR_S) / (paceSim + PACE_PRIOR_S)).coerceIn(0.6, 1.5)
    /** Az érkezési idő igazítása a tényleges tempóhoz. */
    private fun calibrate(r: NavRoute, pr: NavProgress, now: Long): NavProgress {
        val prev = lastRaw
        if (prev != null && lastRawRoute === r) {
            val dt = (now - lastRawAt) / 1000.0
            if (dt in 0.5..30.0) { paceActual += dt; paceSim += prev - pr.remainingS }   // a ráfordított idő és az ugyanennyi út tervezett ideje
        }
        lastRaw = pr.remainingS; lastRawAt = now; lastRawRoute = r
        return pr.copy(remainingS = pr.remainingS * pace())
    }

    /** Ennyi métert kell a manőver pontján túl megtenni, mielőtt a következő manőverről beszélni kezdünk. */
    private val MANEUVER_DONE_M = 10.0

    /** Csak névváltás / egyenes továbbhaladás / körforgalom-elhagyás: külön nem mondjuk be (ettől lenne ismétlődő). */
    private fun silent(t: Int) = t in setOf(1, 2, 3, 7, 8, 22, 27)

    /**
     * Egy manőverhez legfeljebb egyszer minden szakasz: továbbhaladás (a manőver után), 3 km és 1 km (gyors úton),
     * pár száz méter, és a manőver pontján. A „néma” manővereket (névváltás, egyenesen tovább) átugorjuk: a távolság
     * a következő valódi manőverig számít.
     */
    private fun speak(a: ActiveNav, r: NavRoute, pr: NavProgress, ni: Int, v: Double) {
        var ti = ni
        while (ti < r.maneuvers.size - 1 && silent(r.maneuvers[ti].type)) ti++
        val tm = r.maneuvers[ti]
        val dist = (r.mStart[ti] - pr.snap.along).coerceAtLeast(0.0)
        // Az előző manőver végrehajtása: amíg nem jutottunk legalább 10 m-rel (gyorsan ~1,5 mp úttal) túl rajta, a következőről
        // még semmit nem mondunk. Körforgalomnál a kihajtás (27) pontja számít – előbb ki kell érni a körforgalomból.
        run {
            var j = ti - 1
            while (j > 0 && silent(r.maneuvers[j].type) && r.maneuvers[j].type != 27) j--
            if (j >= 1 && pr.snap.along < r.mStart[j] + maxOf(MANEUVER_DONE_M, v * 1.5)) return
        }
        if (ti != speechFor) {
            speechFor = ti; spoken.clear()
            // az előző „…, majd utána …” mondat már bejelentette: csak a „most” marad
            if (ti == preset) spoken.addAll(listOf(Stage.CONTINUE, Stage.KM3, Stage.KM1, Stage.SHORT))
        }
        val slow = a.vehicle == Vehicle.FOOT || a.vehicle == Vehicle.BIKE
        val cur = r.maneuvers.getOrNull(ni - 1)
        val fast = v > 19 || (cur?.ref?.startsWith("M") == true)
        val arrive = tm.type in 4..6
        val mode = VoiceMode.of(prefs.value.voiceMode)
        val names = mode == VoiceMode.INFO
        val prevT = r.maneuvers.getOrNull(ti - 1)                    // az út, amelyről a manőver letér (kijárat felismeréséhez)
        val st = nextStage(dist, v, fast, slow, spoken, mode) ?: return
        spoken.add(st)
        // Manőver-bemondás (3 km, 1 km, rövid táv, ott): az értesítés is jelez – zárt képernyőn / AOD-n felvillan a piktogrammal
        if (st != Stage.CONTINUE) {
            val (main, sub) = bannerText(tm, prevT)
            navNotif.value = NavNotif("${fmtDist(dist)} · $main", sub, maneuverIcon(tm.type), if (tm.type == 26) tm.exitCount else 0, ++alertSeq)
        }
        when (st) {
            Stage.CONTINUE -> {
                // Közeli manőver (a „pár száz méter” ablakon belül): nincs „haladjon tovább …, majd …” – a táv szerinti
                // előre jelzés és a „most” elég, különben ugyanaz hangozna el kétszer egymás után
                val shortM = if (slow) 90.0 else maxOf(220.0, v * 13)
                if (dist <= shortM * 1.3) return
                // Informatív módban útszám, táv és a következő manőver is elhangzik; normál módban utcanév (egyszer) + a következő manőver, útszám és táv nélkül
                val road = if (names) cur?.let { it.streetName ?: it.ref } else cur?.streetName   // normál módban útszám nincs
                val sayRoad = names || (road != null && road != lastRoadSaid)
                if (sayRoad && road != null) lastRoadSaid = road
                say(continuePhrase(cur, dist, tm, sayRoad, names, prevT))
                // Ha a mondat a következő manővert a távjával már bejelentette, a hamarosan jövő azonos előre jelzést nem
                // mondjuk el újra (pl. „…, majd 1,2 km múlva hajtson ki” után 10 mp-cel ne jöjjön „1 kilométer múlva hajtson ki”)
                if (dist <= FAR_NEXT_M) {
                    if (dist < 3500) spoken.add(Stage.KM3)
                    if (dist < 1600) spoken.add(Stage.KM1)
                    if (dist < shortM * 1.8) spoken.add(Stage.SHORT)
                }
            }
            Stage.KM3 -> say("3 kilométer múlva ${actionPhrase(tm, names, prevT)}.")
            Stage.KM1 -> say("1 kilométer múlva ${actionPhrase(tm, names, prevT)}.")
            Stage.SHORT -> say("${spokenDist(dist)} ${actionPhrase(tm, names, prevT)}.")
            Stage.NOW -> {
                if (arrive) return                                           // a megérkezést a megérkezés-figyelő mondja
                // A ponton csak az aktuális teendő; a következőt a saját bemondása hozza, távolsággal („400 méter múlva …”),
                // így nincs elhamarkodott „majd …” (pl. körforgalom után a 1 km-rel későbbi lehajtó)
                val here = if (tm.type == 26) roundaboutPhrase(tm, names, inRoundabout = false) else actionPhrase(tm, names, prevT)
                say(cap(here) + ".")
                preset = -1
            }
        }
    }

    /** Újratervezés a pillanatnyi helyzetből a még hátralévő megállókon át, a menetiránnyal. */
    private fun reroute(p: LatLng) {
        val a = _active.value ?: return
        lastReroute = System.currentTimeMillis()
        _active.value = a.copy(rerouting = true)
        cues.tryEmit(NavCue("route", "Újratervezés…")); say("Útvonal újratervezése.")
        scope.launch {
            // Menetirány csak a GPS-ből (az iránytű a telefon tájolása – tartóban / zsebben rossz irányba kényszerítené az útvonalat)
            val heading = engine.travelCourse()
            val stops = listOf(p) + a.legStops.map { it.at }
            runCatching {
                if (heading == null) fetchRoutes(stops, options(), alternates = 0)
                else coroutineScope {
                    // Alapból a haladási irányba tervezünk (a kiindulópont csak a menetiránnyal egyező úton lehet, nem fordít vissza).
                    // Párhuzamosan irány nélküli tervet is kérünk: ha a visszafordulás SOKKAL rövidebb (pl. 6 km az előre vezető 11 helyett:
                    // legalább 3 perccel és 30 %-kal gyorsabb), és nem gyors úton megyünk (ott nem lehet megfordulni), az nyer.
                    val ahead = async { runCatching { fetchRoutes(stops, options(), alternates = 0, heading = heading) } }
                    val free = async { runCatching { fetchRoutes(stops, options(), alternates = 0) } }
                    val d = ahead.await().getOrNull()?.firstOrNull(); val f = free.await().getOrNull()?.firstOrNull()
                    val canTurn = (engine.state.value.speed ?: 0.0) < 22.0       // ~80 km/h felett (autópálya, gyors főút) nincs hova megfordulni
                    when {
                        d != null && f != null -> listOf(if (canTurn && d.timeS - f.timeS >= 180 && d.timeS >= f.timeS * 1.3) f else d)
                        d != null -> listOf(d)
                        f != null -> listOf(f)
                        else -> ahead.await().getOrThrow()
                    }
                }
            }
                .onSuccess { rs ->
                    val cur = _active.value ?: return@onSuccess
                    _active.value = cur.copy(route = rs.first(), rerouting = false, offRoute = false, progress = null)
                    hint = null; speechFor = -1; spoken.clear(); preset = -1; offSince = 0
                    sendPeers(true)
                }
                .onFailure { e ->
                    _active.value = _active.value?.copy(rerouting = false)
                    if (e !is CancellationException) cues.tryEmit(NavCue("x", e.message ?: "Az újratervezés nem sikerült"))
                }
        }
    }

    /** A szobatársaknak: úticél, várható érkezés, a még hátralévő (egyszerűsített) útvonal. */
    private fun sendPeers(force: Boolean) {
        val a = _active.value ?: return
        val dest = a.legStops.lastOrNull() ?: return
        lastPeerSend = System.currentTimeMillis()
        val seg = a.progress?.snap?.seg ?: 0
        val rest = a.route.points.drop(seg)
        val remS = a.progress?.remainingS ?: a.route.timeS
        val remM = a.progress?.remainingM ?: a.route.lengthM
        peers().sendNav(PeerNav(dest.name, dest.lat, dest.lng, System.currentTimeMillis() + (remS * 1000).toLong(), remM, peerLine(rest), a.vehicle.key))
    }

    // ───────── Félbehagyott navigáció folytatása ─────────
    private var resumeJob: Job? = null
    init {
        // Aktív navigáció közben a hátralévő megállók mentve vannak; befejezéskor / leállításkor törlődnek
        scope.launch {
            _active.map { a -> a?.let { it.legStops to it.vehicle.key } }.distinctUntilChanged().drop(1).collect { v ->
                if (v == null) store.clearNavResume() else store.saveNavResume(v.first, v.second)
            }
        }
        // Újraindulás (frissítés, bezárás, a rendszer leállította) után: kérdés nélkül folytatjuk a saját helyzetből
        val saved = store.loadNavResume()
        if (saved != null && prefs.value.resumeNav) resumeJob = scope.launch {
            engine.setNavigating(true)                                   // a helymeghatározás induljon el
            val me = withTimeoutOrNull(90_000) { engine.state.mapNotNull { it.point }.first() }
            if (me == null) { if (_active.value == null) engine.setNavigating(false); return@launch }
            val (stops, veh) = saved
            _vehicle.value = Vehicle.of(veh)                             // a félbehagyott navigáció saját járművével folytatjuk
            val o = options()
            runCatching { fetchRoutes(listOf(me) + stops.map { it.at }, o, alternates = 0) }
                .onSuccess { rs ->
                    if (_active.value != null) return@onSuccess
                    _plan.value = PlanState(stops = stops, routes = rs, selected = 0, from = me)
                    start()
                    cues.tryEmit(NavCue("navigation", "Navigáció folytatása: ${stops.last().name}"))
                }
                .onFailure { e -> if (e !is CancellationException) { engine.setNavigating(false); cues.tryEmit(NavCue("x", "A navigáció nem folytatható")) } }
        } else if (saved != null) store.clearNavResume()
    }

    /** A navigátor lezárása. */
    fun shutdown() { stop(silent = true); voice.shutdown(); scope.cancel() }
}

/** A navigációs értesítés tartalma (egyetlen, folyamatosan frissülő értesítés). */
data class NavNotif(val title: String, val text: String?, val icon: String, val exit: Int, val alert: Int)
