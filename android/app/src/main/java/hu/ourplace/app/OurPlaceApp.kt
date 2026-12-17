// ══════════════════════════════════════════════════════════════════════════════
// OurPlaceApp.kt — Alkalmazás és függőség-gráf
//
// Az Application osztály és az AppGraph: az alkalmazás szintjén élő objektumok kézi összekötése (nincs DI-
// keretrendszer). Innen indul a P2P, a helymeghatározás, az OTA és a háttérszolgáltatás.
//
// Részei:
//   • OurPlaceApp – az Application, létrehozza a gráfot
//   • AppGraph: állapotfolyamok (szobák, profil, beállítások, helyek)
//   • OTA-frissítés: keresés, letöltés (megmarad), telepítés most vagy később; háttérfrissítés (Android 12+: érintés
//     nélkül, amikor nem zavar – BackgroundUpdate.kt)
//   • Színtéma váltása (cycleTheme)
//   • P2P, SharingEngine, saját napló, útvonal-rögzítő, „Találjanak el hozzám”
//   • Indítás: megosztás folytatása, hálózatfigyelés, offline térkép
//   • Szobaműveletek: létrehozás, csatlakozás, testreszabás, törlés/kilépés, kizárás
//   • Lekérhetőség: csillagozott társak, készenlét, kérések fogadása (csillagnál kérdés nélkül), állandó értesítés szövege
//   • Értesítések: megosztáskérés (nem csillagozott társtól), „elindult” (időponttal)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import hu.ourplace.app.data.InstallState
import hu.ourplace.app.data.LocalProfile
import hu.ourplace.app.data.Updater
import hu.ourplace.app.data.Store
import hu.ourplace.app.data.TrackRecorder
import hu.ourplace.app.domain.*
import hu.ourplace.app.location.LocationSource
import hu.ourplace.app.location.SharingEngine
import hu.ourplace.app.location.SharingService
import hu.ourplace.app.p2p.PeerManager
import hu.ourplace.app.p2p.TurnConfig
import hu.ourplace.app.p2p.WebRtcTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

/** Az Application: induláskor felépíti az AppGraph-ot (ez folytatja a megosztást, indítja a P2P-t és a szolgáltatást). */
class OurPlaceApp : Application() {
    lateinit var graph: AppGraph
    override fun onCreate() { super.onCreate(); graph = AppGraph(this) }
}

// ───────── AppGraph ─────────
/** Kézi függőség-összekötés (nincs DI-keretrendszer): az alkalmazás szintjén élő objektumok. */
class AppGraph(val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val store = Store(app)
    // Települések és irányítószámok (assets/hu_places.tsv) háttérszálon: a helykereséshez, hálózat nélkül
    init { scope.launch(Dispatchers.IO) { runCatching { hu.ourplace.app.domain.GazetteerHolder.data = hu.ourplace.app.domain.Gazetteer.parse(app.assets.open("hu_places.tsv").bufferedReader().use { it.readText() }) } } }
    /** Offline térkép: a körzet előre letöltve, elavulás/költözés esetén háttérfrissítés (csak Wi-Fin). */
    val offlineMap = hu.ourplace.app.data.OfflineMap(app)
    val deviceId: String = store.deviceId()
    val exitRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val closedRooms = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    /** Üveg-értesítések (a webes sonner toast): (fajta: success|error|info|warning, szöveg) */
    val toasts = MutableSharedFlow<hu.ourplace.app.ui.ToastMsg>(extraBufferCapacity = 16)
    /** Rövid felugró üzenet a felületen (kind: success / info / error). */
    fun toast(kind: String, text: String) { toasts.tryEmit(hu.ourplace.app.ui.ToastMsg(kind, text)) }
    val shareRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)

    val rooms = MutableStateFlow(store.loadRooms())
    val profile = MutableStateFlow(store.loadProfile())
    val prefs = MutableStateFlow(store.loadPrefs())
    val personColors = MutableStateFlow(store.loadPersonColors())
    /** Csillagozott társak: kikapcsolt megosztás mellett is lekérhetik a helyzetünket (amíg néznek). */
    val trusted = MutableStateFlow(store.loadTrusted())
    val places = MutableStateFlow(store.loadPlaces())

    // ───────── OTA-frissítés ─────────
    // OTA-frissítés (GitHub Releases): induláskor, előtérbe lépéskor (legfeljebb percenként), kézzel a Beállításokban, és a
    // háttérben 6 óránként. Android 12-től csendben települ (ablak nélkül), amikor nem zavar; különben a szokásos ablak jön.
    val updater = Updater(app)
    /** OpenStreetMap-fiók a fejlesztői fülhöz (új hely beküldése). */
    val osm = hu.ourplace.app.data.OsmAccount(store)
    val availableUpdate = MutableStateFlow<hu.ourplace.app.domain.AppRelease?>(null)
    val updateDismissed = MutableStateFlow(false)
    val updateStatus = MutableStateFlow("idle")          // idle | downloading | ready (letöltve, telepíthető) | permission
    val updatePercent = MutableStateFlow<Int?>(null)
    val updateCheck = MutableStateFlow("idle")           // idle | checking | latest | error
    private var lastCheckAt = 0L
    /** Egyszerre csak egy letöltés fusson (előtér, háttérfeladat és kézi indítás ugyanabba a fájlba írna). */
    private val dlLock = kotlinx.coroutines.sync.Mutex()

    /** Előtérbe hozáskor: a „Később”-re tett frissítés ablaka újra megjelenik (ha nem a háttérben települ), és új verziót is keresünk. */
    fun onForeground() {
        updater.updatedNotice()?.let { toast("success", "Frissült: v$it") }
        val a = availableUpdate.value
        if (a != null && updateStatus.value != "downloading" && !updater.silentPossible(a.versionCode)) updateDismissed.value = false
        checkForUpdate(false)
    }

    /** Háttérbe kerüléskor: ha vár egy csendben telepíthető frissítés, fél perc múlva megpróbáljuk (ha addig nem jössz vissza). */
    fun onBackground() {
        val a = availableUpdate.value ?: return
        if (updater.silentPossible(a.versionCode)) hu.ourplace.app.data.UpdateJobs.scheduleSoon(app, 30_000L)
    }

    /** Most nem zavar a frissítés (újraindul az app): nincs előtérben, nem navigálsz, senki sem néz és nem kért le. */
    private fun quietNow(): Boolean = !engine.isVisible && navigator.active.value == null && !peers.watched.value && engine.state.value.pulledBy.isEmpty()

    /** A csomag letöltése (ha még nincs meg), egyszerre csak egy. */
    private suspend fun fetchApk(r: AppRelease, onProgress: (Int?) -> Unit): java.io.File? = dlLock.withLock {
        withContext(Dispatchers.IO) { updater.downloaded(r.versionCode) } ?: updater.download(r.apk, r.versionCode, onProgress)
    }

    /**
     * Háttérfrissítés egy lépése (a BackgroundUpdate ütemezője hívja): keresés, letöltés bármilyen hálózaton, majd csendes
     * telepítés, ha épp nem zavar. @return kell-e hamarosan újra próbálni (letöltés megszakadt, vagy most nem alkalmas).
     */
    suspend fun backgroundUpdate(): Boolean {
        val repo = BuildConfig.RELEASE_REPOSITORY
        if (!validRepository(repo)) return false
        val r = runCatching { updater.latest(repo) }.getOrNull() ?: availableUpdate.value ?: return false
        if (!needsUpdate(updater.installedVersionCode(), r.versionCode)) return false
        if (availableUpdate.value?.versionCode != r.versionCode) availableUpdate.value = r
        if (android.os.Build.VERSION.SDK_INT < 31) return false                  // Android 12 alatt csak a szokásos ablak
        if (!updater.silentPossible(r.versionCode)) return false                 // előtérben a szokásos ablak jön
        if (updateStatus.value == "downloading") return true
        val apk = fetchApk(r) {} ?: return true
        updateStatus.value = "ready"
        if (!quietNow()) return true
        engine.logNote("frissítés: v${r.version} (build ${r.versionCode}) csendes telepítése")
        val started = if (android.os.Build.VERSION.SDK_INT >= 31) updater.installSilently(apk, r.versionCode) else false
        if (!started) { updater.noteFailure(r.versionCode); return true }
        return false
    }

    /** A csendes telepítés eredménye: megerősítést kért → erre a verzióra a szokásos ablak; hiba → napló, később újra. */
    fun onSilentResult(status: Int, code: Long, sessionId: Int, message: String?) {
        when (status) {
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> engine.logNote("frissítés: build $code telepítve")
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                updater.abandon(sessionId); updater.markBlocked(code)
                engine.logNote("frissítés: a rendszer megerősítést kér – build $code a szokásos ablakkal")
            }
            else -> { updater.noteFailure(code); engine.logNote("frissítés: build $code sikertelen ($status${message?.let { ": $it" } ?: ""})") }
        }
    }

    /** Új kiadás keresése a GitHubon (automatikusan percenként legfeljebb egyszer; kézzel azonnal), és a frissítési ablak előkészítése. */
    fun checkForUpdate(manual: Boolean) {
        val repo = BuildConfig.RELEASE_REPOSITORY
        if (!validRepository(repo)) { if (manual) updateCheck.value = "error"; return }
        if (!manual && System.currentTimeMillis() - lastCheckAt < 60_000) return
        lastCheckAt = System.currentTimeMillis()
        if (manual) updateCheck.value = "checking"
        scope.launch {
            withContext(Dispatchers.IO) { updater.cleanup(updater.installedVersionCode()) }      // a már telepített verzió csomagja törölhető
            runCatching { updater.latest(repo) }.onSuccess { r ->
                if (r != null && needsUpdate(updater.installedVersionCode(), r.versionCode)) {
                    // Csendben telepíthető (Android 12+): nincs felugró ablak – letöltjük, és bezáráskor magától feltelepül
                    val silent = !manual && updater.silentPossible(r.versionCode)
                    availableUpdate.value = r; updateDismissed.value = silent; updateCheck.value = "idle"
                    if (silent) {
                        if (updater.firstAnnounce(r.versionCode)) toast("info", "Új verzió: v${r.version} – bezáráskor magától települ")
                        if (updateStatus.value != "downloading") scope.launch {
                            updateStatus.value = "downloading"; updatePercent.value = null
                            updateStatus.value = if (fetchApk(r) { updatePercent.value = it } != null) "ready" else "idle"
                        }
                        return@onSuccess
                    }
                    // Ha a csomag már le van töltve (korábban „Később”, vagy megszakadt a telepítés), újra letöltés nélkül felajánljuk
                    if (updateStatus.value != "downloading") updateStatus.value = if (withContext(Dispatchers.IO) { updater.downloaded(r.versionCode) } != null) "ready" else "idle"
                }
                else updateCheck.value = if (manual) "latest" else "idle"
            }.onFailure { updateCheck.value = if (manual) "error" else "idle" }
        }
    }

    /** Letöltés (ha még nincs meg), majd telepítés. A letöltött csomag a telepítés után is megmarad, amíg az új verzió fel nem kerül. */
    fun startUpdate() {
        val r = availableUpdate.value ?: return
        if (updateStatus.value == "downloading") return
        scope.launch {
            var apk = withContext(Dispatchers.IO) { updater.downloaded(r.versionCode) }
            if (apk == null) {
                updateStatus.value = "downloading"; updatePercent.value = null
                apk = fetchApk(r) { updatePercent.value = it }
                if (apk == null) { updateStatus.value = "idle"; updateDismissed.value = true; updater.openInBrowser(r.apk); return@launch }   // tartalék: böngésző
            }
            updateStatus.value = "ready"
            when (updater.install(apk)) {
                InstallState.INSTALLING -> updateDismissed.value = true
                InstallState.NEEDS_PERMISSION -> updateStatus.value = "permission"
                InstallState.FAILED -> { updateDismissed.value = true; updater.openInBrowser(r.apk) }
            }
        }
    }
    /** „Később”: a frissítési ablak elrejtése (a következő előtérbe vételkor újra megjelenik). */
    fun dismissUpdate() { if (updateStatus.value != "downloading") updateDismissed.value = true }

    // ───────── P2P, helyzetmotor, útvonal-rögzítés ─────────
    private val turn = BuildConfig.TURN_URLS.takeIf { it.isNotBlank() }?.let { TurnConfig(it.split(","), BuildConfig.TURN_USERNAME.ifBlank { null }, BuildConfig.TURN_CREDENTIAL.ifBlank { null }) }
    private val transport by lazy { WebRtcTransport(app, BuildConfig.NOSTR_RELAYS.split(","), turn) }
    val peers: PeerManager = PeerManager(store, transport, { t, r -> onRoomGone(t, r) }, { dev -> onAsk(dev) })
    /** A saját napló (hol, mennyi ideig, mennyit utaztál): a telefonon marad; utcanév csak engedélyezett címeknél. */
    val journal = hu.ourplace.app.data.JournalRecorder(app) { prefs.value.addressConsent == "yes" }
    val engine = SharingEngine(app, store, LocationSource(app), { peers }, hu.ourplace.app.data.MeasureRecorder(app), journal)
    /** Útvonal-rögzítés (saját és mások); a „self” kulcs a saját személy azonosítója a térképen. */
    val recorder = TrackRecorder(store, scope, engine.track, peers.state, hu.ourplace.app.ui.SELF)
    /** Útvonaltervező és navigáció (a társak a megosztáson át látják az úticélt és az érkezést). */
    val navigator = hu.ourplace.app.location.Navigator(app, store, engine, { peers }, prefs, ::toast)
    /** „Találjanak el hozzám”: csak bekapcsolt megosztás mellett él, a megosztás leállításakor kikapcsol. */
    val meeting = MutableStateFlow(false)
    /** „Találjanak el hozzám” be- / kikapcsolása (a társak útvonalat kapnak hozzánk). */
    fun setMeeting(on: Boolean) { meeting.value = on; peers.setMeeting(on) }

    /**
     * Készenlét: a megosztás ki van kapcsolva, de van csillagozott társ – a szobákban maradunk (GPS nélkül, a CPU alszik), hogy
     * lekérhessenek. Az indító (init) blokk előtt kell állnia: ott már használjuk.
     */
    val standby: StateFlow<Boolean> = combine(engine.state.map { it.sharing }, trusted) { s, t -> !s && t.isNotEmpty() }.stateIn(scope, SharingStarted.Eagerly, false)

    // ───────── Indítás ─────────
    init {
        dropPullNotifications()
        peers.askResponder = { dev -> onAsk(dev) }
        peers.setTrustOut(trusted.value)
        peers.sync(rooms.value, deviceId, profile.value)
        engine.setPlaces(places.value)
        scope.launch { engine.state.map { it.sharing }.distinctUntilChanged().collect { on -> if (!on && meeting.value) setMeeting(false) } }
        // Az előtér-szolgáltatás a megosztás vagy a navigáció idejére fut
        scope.launch {
            // Készenlétben (lekérhető) is fut: GPS nélkül, a CPU alszik – csak a szobákban maradunk
            combine(engine.state.map { it.live }, navigator.active.map { it != null }, standby) { s, n, sb -> s || n || sb }.distinctUntilChanged().collect { on ->
                val i = Intent(app, SharingService::class.java)
                // Háttérből (pl. a rendszer újraindította a folyamatot) az előtér-szolgáltatás indítása kivételt dobhat: ilyenkor a sticky szolgáltatás úgyis újraindul
                runCatching { if (on) ContextCompat.startForegroundService(app, i) else app.stopService(i) }
            }
        }
        // Az állandó értesítés szövege: navigáció közben a következő manőver
        scope.launch {
            var lastAlert = -1
            combine(navigator.notifText, navigator.navNotif, engine.state.map { it.sharing }.distinctUntilChanged(),
                combine(engine.state.map { it.pulledBy }.distinctUntilChanged(), standby) { a, b -> a to b }) { t, n, s, _ -> Triple(t, n, s) }.collect { (t, n, s) ->
                if (!s && navigator.active.value == null && idleText() == null) return@collect
                // Manőver-bemondásnál jelez (zárképernyő / AOD felvillan) – de csak ha az app nincs előtérben
                val alert = n != null && n.alert != lastAlert && lastAlert != -1 && !engine.isVisible
                lastAlert = n?.alert ?: lastAlert
                val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                runCatching { nm.notify(SharingService.NOTIF_ID, SharingService.notification(app, t, s, n, false, idleText())) }
                if (alert && n != null) SharingService.turnAlert(app, n, wakeScreen = prefs.value.wakeOnTurn)
                if (n == null) SharingService.clearTurnAlert(app)
            }
        }
        // Újraindított folyamat: ha a megosztás be volt kapcsolva és a helyengedély megvan, folytatjuk; különben kikapcsoljuk (ne maradjon „be” állapot működés nélkül)
        if (prefs.value.sharing) {
            if (hu.ourplace.app.ui.Perms.anyLocation(app)) { engine.setPermissionGranted(true); engine.setSharing(true) }
            else updatePrefs { it.copy(sharing = false) }
        }
        watchNetwork()
        scope.launch { peers.departures.collect { (dev, name, t) -> notifyDeparture(dev, name, t) } }
        offlineMap.ensureLast()
        // Háttérfrissítés: 6 óránként a rendszer ütemezője indítja (BackgroundUpdate.kt)
        hu.ourplace.app.data.UpdateJobs.schedulePeriodic(app)
        scope.launch { engine.state.map { it.point }.filterNotNull().first().let { offlineMap.ensure(it.lat, it.lng) } }
    }

    /** A webes `online` esemény megfelelője: hálózat-visszatérés / hálózatváltás után azonnal újracsatlakozunk és újraközlünk; a Wi-Fi-váltás a saját hely ellenőrzését is indítja. */
    private var lastNetWake = 0L
    /** Hálózatváltás figyelése: újracsatlakozás a szobákhoz, offline térkép frissítése. */
    private fun watchNetwork() {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        runCatching {
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    val now = System.currentTimeMillis()
                    if (now - lastNetWake < 4000) return
                    lastNetWake = now
                    main.post { peers.wake(); offlineMap.ensureLast() }
                }
                // Wi-Fi ↔ mobil: a saját hely ellenőrzéséhez (a Wi-Fi elvesztése / visszatérése az indulás / érkezés jele)
                // A hálózat azonosítója is megy: másik Wi-Fi-re váltás (pl. az autó hotspotja) megszakításnak számít
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                    val wifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    main.post { engine.onNetwork(wifi, network.networkHandle) }
                }
                // Elveszett a (korábbi) alapértelmezett hálózat: nem feltétlenül a Wi-Fi – a mostani alapértelmezettet kérdezzük meg
                // (ha a mobilnet elvesztése a Wi-Fi-re váltás után érkezik, nem jelzünk téves Wi-Fi-vesztést)
                override fun onLost(network: android.net.Network) {
                    val now = runCatching { cm.activeNetwork?.takeIf { it != network } }.getOrNull()
                    val caps = now?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
                    val wifi = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                    main.post { engine.onNetwork(wifi, now?.networkHandle ?: 0L) }
                }
            })
        }
    }

    // ───────── Profil, beállítások, helyek ─────────
    private fun resync() = peers.sync(rooms.value, deviceId, profile.value)
    /** A szobalista mentése és a P2P újraszinkronizálása. */
    private fun setRooms(r: List<SavedRoom>) { rooms.value = r; store.saveRooms(r); resync() }

    /** A saját profil (név, kép) mentése és kiküldése a társaknak. */
    fun saveProfile(p: LocalProfile) { profile.value = p; store.saveProfile(p); resync() }
    /** Beállítások módosítása és mentése (a motor újraértékeli az energia-módot). */
    fun updatePrefs(f: (hu.ourplace.app.data.Prefs) -> hu.ourplace.app.data.Prefs) { prefs.value = f(prefs.value); store.savePrefs(prefs.value); engine.deepSleepPref = prefs.value.deepSleep }
    /** Színtéma (rejtett: dupla koppintás a fejlécben lévő márkanévre). Az indítóikon a MainActivity.onStop-ban követi. */
    fun cycleTheme() = updatePrefs { it.copy(colorTheme = hu.ourplace.app.ui.ThemeId.of(it.colorTheme).next().key) }
    // ───────── Lekérhetőség (csillagozott társak) ─────────
    fun setTrusted(dev: String, on: Boolean) { trusted.value = if (on) trusted.value + dev else trusted.value - dev; store.saveTrusted(trusted.value); peers.setTrustOut(trusted.value) }
    /** Az állandó értesítés szövege megosztás nélkül: ki látja épp (lekérés), vagy hogy lekérhető vagy. */
    fun idleText(): String? {
        val by = engine.state.value.pulledBy
        if (by.isNotEmpty()) return by.joinToString(", ") { peers.state.value.people[it]?.name ?: "Valaki" } + " épp látja a helyzetedet"
        return if (standby.value) "Lekérhető vagy: a csillagozott társaid megnézhetik, hol vagy" else null
    }
    /** Helyzetkérés érkezett: csillagozott társnak kérdés nélkül indul (amíg nézi, csak ő látja); különben a szokásos kérés. */
    private fun onAsk(dev: String): String {
        if (engine.state.value.sharing) return "sharing"
        if (dev in trusted.value) {
            val perm = hu.ourplace.app.ui.Perms.anyLocation(app)
            engine.setPermissionGranted(perm)
            if (!perm) return "noperm"
            // Igazolt tartózkodásnál a csomag mérés nélkül megy (engedély sem kell hozzá). Különben háttérből a „Mindig” engedély
            // nélkül a mérés csak akkor sikerül, ha a szolgáltatás még előtérből indult: ha 12 mp alatt nem megy friss válasz, a kérő
            // megtudja az okát
            val started = System.currentTimeMillis()
            if (engine.pullStart(dev)) {
                // Külön értesítés nincs: az állandó értesítés mutatja, ki látja épp („Ági épp látja a helyzetedet”), utána visszaáll
                if (!engine.isVisible && !hu.ourplace.app.ui.Perms.background(app)) scope.launch {
                    kotlinx.coroutines.delay(12_000)
                    if (dev in engine.state.value.pulledBy && engine.pullFreshAt < started) peers.sendAskReply(dev, "nobg")
                }
                return "pull"
            }
        }
        shareRequests.tryEmit(dev); notifyShareAsk(dev)
        return "ask"
    }
    /** A korábbi verziók külön lekérés-értesítései (minden megnézésnél új volt): a csatornájuk és a régi értesítések törlése. */
    private fun dropPullNotifications() {
        runCatching { (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).deleteNotificationChannel("pulls") }
    }

    /** Egy személy (vagy a saját) jelölőszínének beállítása; null: alapszín. */
    fun setPersonColor(id: String, color: String?) { personColors.value = setPersonColor(personColors.value, id, color); store.savePersonColors(personColors.value) }
    /** A saját helyek (otthon, munka…) mentése, és átadása a motornak (Wi-Fi-felismerés, rögzítés). */
    fun savePlaces(p: List<Place>) { places.value = p; store.savePlaces(p); engine.setPlaces(p) }

    // ───────── Szobaműveletek ─────────
    /** A webes createRoom: „Szobám” / „Szobám N” néven jön létre, utána a megosztás ablak nyílik. */
    fun createRoom(): SavedRoom {
        val a = createRoomAuthority()
        val owned = rooms.value.count { it.owner }
        val room = SavedRoom(generateRoomToken(), if (owned > 0) "Szobám ${owned + 1}" else "Szobám", true, System.currentTimeMillis(), DEFAULT_ROOM_COLOR, a.ownerKey, a.ownerPrivateKey)
        setRooms(addRoom(rooms.value, room)); return room
    }
    /** A webes joinRoom pontos szabályaival és szövegeivel. */
    fun joinRoom(token: String, name: String?, color: String?, ownerKey: String?) {
        val existing = rooms.value.firstOrNull { it.token == token }
        when {
            existing?.owner == true -> toast("info", "Ez a te szobád: ugyanarról az eszközről nem veheted fel magad tagként.")
            store.loadControls().any { it.kind == "kick" && it.token == token && it.target == deviceId } ->
                toast("error", "Ebből a szobából a létrehozó eltávolított, ezért nem csatlakozhatsz újra.")
            existing != null -> if (existing.ownerKey == null && ownerKey != null) {
                setRooms(rooms.value.map { if (it.token == token && it.ownerKey == null) it.copy(ownerKey = ownerKey) else it })
                toast("success", "A gazda kulcsa hozzáadva: a szoba törlése és az eltávolítások mostantól hozzád is megérkeznek.")
            } else toast("info", "Ebben a szobában már benne vagy.")
            else -> {
                setRooms(addRoom(rooms.value, SavedRoom(token, name?.takeIf { it.isNotBlank() } ?: "Meghívott szoba", false, System.currentTimeMillis(), color?.takeIf { isRoomColor(it) } ?: DEFAULT_ROOM_COLOR, ownerKey)))
                toast("success", "Csatlakoztál. Amint a többiek is online vannak, látjátok egymást.")
            }
        }
    }
    /** Szoba átnevezése és színének beállítása (csak nálunk). */
    fun customizeRoom(token: String, name: String, color: String) = setRooms(customizeRoom(rooms.value, token, name, color))
    /** Gazdánál aláírt „close” megy a tagoknak, majd helyben törlődik; tagnál csak a helyi kilépés. */
    fun deleteOrLeave(token: String) {
        val r = rooms.value.firstOrNull { it.token == token } ?: return
        if (r.owner && r.ownerPrivateKey != null && r.ownerKey != null) peers.sendControl(signRoomControl(token, RoomAuthority(r.ownerKey, r.ownerPrivateKey), "close", null))
        peers.forgetRoom(token)
        setRooms(removeRoom(rooms.value, token))
        toast("success", if (r.owner) (if (r.ownerPrivateKey != null) "A szoba törölve." else "A régi szobát eltávolítottam erről a készülékről.") else "Kiléptél a szobából.")
    }
    /** Tag kizárása a szobából (gazdaként, aláírt művelettel). */
    fun kick(token: String, dev: String) {
        val r = rooms.value.firstOrNull { it.token == token } ?: return
        if (dev == deviceId || !r.owner || r.ownerPrivateKey == null || r.ownerKey == null) return
        peers.sendControl(signRoomControl(token, RoomAuthority(r.ownerKey, r.ownerPrivateKey), "kick", dev))
    }
    /** A szoba megszűnt vagy kizártak belőle: eltávolítás a listából és értesítés. */
    private fun onRoomGone(token: String, reason: String) {
        val room = rooms.value.firstOrNull { it.token == token }
        setRooms(removeRoom(rooms.value, token)); closedRooms.tryEmit(token to reason)
        if (room != null && !room.owner) toast("info", if (reason == "kicked") "A létrehozó eltávolított ${article(room.name)} „${room.name}” szobából." else "${cap(article(room.name))} „${room.name}” szobát a létrehozója törölte.")
    }

    // ───────── Értesítés ─────────
    private fun notifyDeparture(dev: String, name: String, at: Long = System.currentTimeMillis()) {
        val hm = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(at))
        toast("info", "$name elindult ($hm)")
        hu.ourplace.app.location.playDeparture(scope)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // A hangot az alkalmazás adja (három putty), ezért a csatorna néma; a rezgés miatt felül is megjelenik
        nm.createNotificationChannel(NotificationChannel("departures", "Elindulás-jelzés", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null); enableVibration(true); vibrationPattern = longArrayOf(0, 80) })
        val open = android.app.PendingIntent.getActivity(app, 0, Intent(app, hu.ourplace.app.ui.MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            nm.notify("departure".hashCode() xor dev.hashCode(), NotificationCompat.Builder(app, "departures").setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("$name elindult").setContentText("$hm-kor elhagyta a helyet, ahol eddig állt. Koppints, ha meg szeretnéd nézni.")
                .setWhen(at).setShowWhen(true).setContentIntent(open).setAutoCancel(true).build())
        }
    }

    /** Értesítés: egy (nem csillagozott) társ kéri, hogy osszuk meg a helyzetünket. */
    private fun notifyShareAsk(dev: String) {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("asks", "Megosztáskérések", NotificationManager.IMPORTANCE_HIGH))
        val name = peers.state.value.people[dev]?.name ?: "Valaki"
        val open = android.app.PendingIntent.getActivity(app, 0, Intent(app, hu.ourplace.app.ui.MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        nm.notify(dev.hashCode(), NotificationCompat.Builder(app, "asks").setSmallIcon(R.drawable.ic_stat).setContentTitle("Megosztást kér")
            .setContentText("$name szeretné látni a helyzetedet").setContentIntent(open).setAutoCancel(true).build())
    }
}
