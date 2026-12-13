// ══════════════════════════════════════════════════════════════════════════════
// OurPlaceApp.kt — Alkalmazás és függőség-gráf
//
// Az Application osztály és az AppGraph: az alkalmazás szintjén élő objektumok kézi összekötése (nincs DI-
// keretrendszer). Innen indul a P2P, a helymeghatározás, az OTA és a háttérszolgáltatás.
//
// Részei:
//   • OurPlaceApp – az Application, létrehozza a gráfot
//   • AppGraph: állapotfolyamok (szobák, profil, beállítások, helyek)
//   • OTA-frissítés: keresés, letöltés (megmarad), telepítés most vagy később
//   • Színtéma váltása (cycleTheme)
//   • P2P, SharingEngine, útvonal-rögzítő, „Találjanak el hozzám”
//   • Indítás: megosztás folytatása, hálózatfigyelés, offline térkép
//   • Szobaműveletek: létrehozás, csatlakozás, testreszabás, törlés/kilépés, kizárás
//   • Értesítés megosztáskérésről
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
    fun toast(kind: String, text: String) { toasts.tryEmit(hu.ourplace.app.ui.ToastMsg(kind, text)) }
    val shareRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)

    val rooms = MutableStateFlow(store.loadRooms())
    val profile = MutableStateFlow(store.loadProfile())
    val prefs = MutableStateFlow(store.loadPrefs())
    val personColors = MutableStateFlow(store.loadPersonColors())
    val places = MutableStateFlow(store.loadPlaces())

    // ───────── OTA-frissítés ─────────
    // OTA-frissítés (GitHub Releases): induláskor, előtérbe lépéskor (legfeljebb percenként) és kézzel a Beállításokban
    val updater = Updater(app)
    /** OpenStreetMap-fiók a fejlesztői fülhöz (új hely beküldése). */
    val osm = hu.ourplace.app.data.OsmAccount(store)
    val availableUpdate = MutableStateFlow<hu.ourplace.app.domain.AppRelease?>(null)
    val updateDismissed = MutableStateFlow(false)
    val updateStatus = MutableStateFlow("idle")          // idle | downloading | ready (letöltve, telepíthető) | permission
    val updatePercent = MutableStateFlow<Int?>(null)
    val updateCheck = MutableStateFlow("idle")           // idle | checking | latest | error
    private var lastCheckAt = 0L

    /** Előtérbe hozáskor: a „Később”-re tett frissítés ablaka újra megjelenik, és új verziót is keresünk. */
    fun onForeground() {
        if (availableUpdate.value != null && updateStatus.value != "downloading") updateDismissed.value = false
        checkForUpdate(false)
    }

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
                    availableUpdate.value = r; updateDismissed.value = false; updateCheck.value = "idle"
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
                apk = updater.download(r.apk, r.versionCode) { updatePercent.value = it }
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
    fun dismissUpdate() { if (updateStatus.value != "downloading") updateDismissed.value = true }

    // ───────── P2P, helyzetmotor, útvonal-rögzítés ─────────
    private val turn = BuildConfig.TURN_URLS.takeIf { it.isNotBlank() }?.let { TurnConfig(it.split(","), BuildConfig.TURN_USERNAME.ifBlank { null }, BuildConfig.TURN_CREDENTIAL.ifBlank { null }) }
    private val transport by lazy { WebRtcTransport(app, BuildConfig.NOSTR_RELAYS.split(","), turn) }
    val peers: PeerManager = PeerManager(store, transport, { t, r -> onRoomGone(t, r) }, { dev -> shareRequests.tryEmit(dev); notifyShareAsk(dev) })
    val engine = SharingEngine(app, store, LocationSource(app), { peers }, hu.ourplace.app.data.MeasureRecorder(app))
    /** Útvonal-rögzítés (saját és mások); a „self” kulcs a saját személy azonosítója a térképen. */
    val recorder = TrackRecorder(store, scope, engine.track, peers.state, hu.ourplace.app.ui.SELF)
    /** Útvonaltervező és navigáció (a társak a megosztáson át látják az úticélt és az érkezést). */
    val navigator = hu.ourplace.app.location.Navigator(app, store, engine, { peers }, prefs, ::toast)
    /** „Találjanak el hozzám”: csak bekapcsolt megosztás mellett él, a megosztás leállításakor kikapcsol. */
    val meeting = MutableStateFlow(false)
    fun setMeeting(on: Boolean) { meeting.value = on; peers.setMeeting(on) }

    // ───────── Indítás ─────────
    init {
        peers.sync(rooms.value, deviceId, profile.value)
        engine.setPlaces(places.value)
        scope.launch { engine.state.map { it.sharing }.distinctUntilChanged().collect { on -> if (!on && meeting.value) setMeeting(false) } }
        // Az előtér-szolgáltatás a megosztás vagy a navigáció idejére fut
        scope.launch {
            combine(engine.state.map { it.sharing }, navigator.active.map { it != null }) { s, n -> s || n }.distinctUntilChanged().collect { on ->
                val i = Intent(app, SharingService::class.java)
                // Háttérből (pl. a rendszer újraindította a folyamatot) az előtér-szolgáltatás indítása kivételt dobhat: ilyenkor a sticky szolgáltatás úgyis újraindul
                runCatching { if (on) ContextCompat.startForegroundService(app, i) else app.stopService(i) }
            }
        }
        // Az állandó értesítés szövege: navigáció közben a következő manőver
        scope.launch {
            var lastAlert = -1
            combine(navigator.notifText, navigator.navNotif, engine.state.map { it.sharing }.distinctUntilChanged()) { t, n, s -> Triple(t, n, s) }.collect { (t, n, s) ->
                if (!s && navigator.active.value == null) return@collect
                // Manőver-bemondásnál jelez (zárképernyő / AOD felvillan) – de csak ha az app nincs előtérben
                val alert = n != null && n.alert != lastAlert && lastAlert != -1 && !engine.isVisible
                lastAlert = n?.alert ?: lastAlert
                val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                runCatching { nm.notify(SharingService.NOTIF_ID, SharingService.notification(app, t, s, n, false)) }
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
        watchDepartures()
        offlineMap.ensureLast()
        scope.launch { engine.state.map { it.point }.filterNotNull().first().let { offlineMap.ensure(it.lat, it.lng) } }
    }

    /** A webes `online` esemény megfelelője: hálózat-visszatérés / hálózatváltás után azonnal újracsatlakozunk és újraközlünk. */
    private var lastNetWake = 0L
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
            })
        }
    }

    // ───────── Profil, beállítások, helyek ─────────
    private fun resync() = peers.sync(rooms.value, deviceId, profile.value)
    private fun setRooms(r: List<SavedRoom>) { rooms.value = r; store.saveRooms(r); resync() }

    fun saveProfile(p: LocalProfile) { profile.value = p; store.saveProfile(p); resync() }
    fun updatePrefs(f: (hu.ourplace.app.data.Prefs) -> hu.ourplace.app.data.Prefs) { prefs.value = f(prefs.value); store.savePrefs(prefs.value); engine.deepSleepPref = prefs.value.deepSleep }
    /** Színtéma (rejtett: dupla koppintás a fejlécben lévő márkanévre). Az indítóikon a MainActivity.onStop-ban követi. */
    fun cycleTheme() = updatePrefs { it.copy(colorTheme = hu.ourplace.app.ui.ThemeId.of(it.colorTheme).next().key) }
    fun setPersonColor(id: String, color: String?) { personColors.value = setPersonColor(personColors.value, id, color); store.savePersonColors(personColors.value) }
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
    fun customizeRoom(token: String, name: String, color: String) = setRooms(customizeRoom(rooms.value, token, name, color))
    /** Gazdánál aláírt „close” megy a tagoknak, majd helyben törlődik; tagnál csak a helyi kilépés. */
    fun deleteOrLeave(token: String) {
        val r = rooms.value.firstOrNull { it.token == token } ?: return
        if (r.owner && r.ownerPrivateKey != null && r.ownerKey != null) peers.sendControl(signRoomControl(token, RoomAuthority(r.ownerKey, r.ownerPrivateKey), "close", null))
        peers.forgetRoom(token)
        setRooms(removeRoom(rooms.value, token))
        toast("success", if (r.owner) (if (r.ownerPrivateKey != null) "A szoba törölve." else "A régi szobát eltávolítottam erről a készülékről.") else "Kiléptél a szobából.")
    }
    fun kick(token: String, dev: String) {
        val r = rooms.value.firstOrNull { it.token == token } ?: return
        if (dev == deviceId || !r.owner || r.ownerPrivateKey == null || r.ownerKey == null) return
        peers.sendControl(signRoomControl(token, RoomAuthority(r.ownerKey, r.ownerPrivateKey), "kick", dev))
    }
    private fun onRoomGone(token: String, reason: String) {
        val room = rooms.value.firstOrNull { it.token == token }
        setRooms(removeRoom(rooms.value, token)); closedRooms.tryEmit(token to reason)
        if (room != null && !room.owner) toast("info", if (reason == "kicked") "A létrehozó eltávolított ${article(room.name)} „${room.name}” szobából." else "${cap(article(room.name))} „${room.name}” szobát a létrehozója törölte.")
    }

    // ───────── Követett személy elindulása ─────────
    private fun watchDepartures() {
        val stays = HashMap<String, Stay>(); val seen = HashMap<String, Long>()
        scope.launch {
            peers.state.collect { net ->
                stays.keys.retainAll(net.people.values.filter { it.sharing }.map { it.deviceId }.toSet())
                for (person in net.people.values) {
                    if (!person.sharing || !person.online) continue
                    val last = person.points.lastOrNull() ?: continue
                    val at = person.at ?: continue
                    if (seen.put(person.deviceId, at) == at) continue          // nincs új mérés
                    val (next, departed) = departureStep(stays[person.deviceId], LatLng(last.lat, last.lng), at, person.acc, person.stoppedSince, person.speed)
                    stays[person.deviceId] = next
                    if (departed) notifyDeparture(person.deviceId, person.name)
                }
            }
        }
    }

    // ───────── Értesítés ─────────
    private fun notifyDeparture(dev: String, name: String) {
        toast("info", "$name elindult")
        hu.ourplace.app.location.playDeparture(scope)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // A hangot az alkalmazás adja (három putty), ezért a csatorna néma; a rezgés miatt felül is megjelenik
        nm.createNotificationChannel(NotificationChannel("departures", "Elindulás-jelzés", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null); enableVibration(true); vibrationPattern = longArrayOf(0, 80) })
        val open = android.app.PendingIntent.getActivity(app, 0, Intent(app, hu.ourplace.app.ui.MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            nm.notify("departure".hashCode() xor dev.hashCode(), NotificationCompat.Builder(app, "departures").setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("$name elindult").setContentText("Elhagyta a helyet, ahol eddig állt.").setContentIntent(open).setAutoCancel(true).build())
        }
    }

    private fun notifyShareAsk(dev: String) {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("asks", "Megosztáskérések", NotificationManager.IMPORTANCE_HIGH))
        val name = peers.state.value.people[dev]?.name ?: "Valaki"
        val open = android.app.PendingIntent.getActivity(app, 0, Intent(app, hu.ourplace.app.ui.MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        nm.notify(dev.hashCode(), NotificationCompat.Builder(app, "asks").setSmallIcon(R.drawable.ic_stat).setContentTitle("Megosztást kér")
            .setContentText("$name szeretné látni a helyzetedet").setContentIntent(open).setAutoCancel(true).build())
    }
}
