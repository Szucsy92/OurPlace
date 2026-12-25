// ══════════════════════════════════════════════════════════════════════════════
// PeerManager.kt — Szobák és társak kezelése
//
// A szobák közvetlen kapcsolatai, a bejövő üzenetek feldolgozása, tagnévsor, személyek állapota, aláírt gazdai
// műveletek.
//
// Részei:
//   • RemotePerson / PeerState
//   • Belső állapot, „nézem”-jelzés (pontos / takarékos mód), szívverés, őrkutya
//   • Kizárások, névsor, számlálók
//   • Kinek küldünk (viewers)
//   • Szobák szinkronja, be- és kilépés
//   • Bejövő üzenetek (hello, loc, ctrl, ask / askr, watch, meet, dep, trust)
//   • Újracsatlakozás, wake
//   • Kimenő: helyzet (csak a nézőknek), „Találjanak el”, gazdai műveletek, kérések
//   • Fókusz – kiket nézünk (a képen lévők + akiknek még nem ismerjük a helyzetét)
//   • Lekérés – közönség (audience): kikapcsolt megosztásnál csak a lekérő kapja (a naplóból küldött csomag azonnal); függő kérések a „hi”-ban
//   • Csillagok – kik csillagoztak minket (trustedBy), mi kiket (trustOut); kérésválaszok
//   • „Elindult” jelzés – küldés a reléken át (ismétléssel), fogadás értesítéshez
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.p2p

import android.os.Handler
import android.os.Looper
import hu.ourplace.app.data.LocalProfile
import hu.ourplace.app.data.Store
import hu.ourplace.app.domain.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

// ───────── Állapottípusok ─────────
data class RemotePerson(
    val deviceId: String, val name: String = "Névtelen", val avatar: String? = null, val color: String = colorForDevice(deviceId),
    val points: List<TrackPoint> = emptyList(), val speed: Double? = null, val acc: Double? = null, val at: Long? = null,
    val heading: Double? = null, val battery: Double? = null, val since: Long? = null, val online: Boolean = true,
    val sharing: Boolean = false, val transport: TransportMode? = null, val measurementAt: Long? = null, val stoppedSince: Long? = null, val place: hu.ourplace.app.domain.PlaceVisit? = null,
    /** Tartózkodás: a mostani (bármely helyen) és az előző (honnan, mettől meddig) – a saját óránkra átszámolva. */
    val stay: hu.ourplace.app.domain.StayInfo? = null, val prevStay: hu.ourplace.app.domain.StayInfo? = null,
    /** „Találjanak el hozzám” be van kapcsolva nála. */
    val meeting: Boolean = false,
    /** Épp navigál: úticél, várható érkezés, útvonal (null = nem navigál). */
    val nav: PeerNav? = null,
)

/** A P2P-réteg állapota a felületnek: személyek, szobánkénti társak, tagnévsorok, profilképek, csillagok. */
data class PeerState(
    val people: Map<String, RemotePerson> = emptyMap(), val roomPeers: Map<String, Int> = emptyMap(),
    val roomMembers: Map<String, List<String>> = emptyMap(), val roster: Rosters = emptyMap(),
    val avatars: Avatars = emptyMap(), val connectIssues: Int = 0,
    /** Akik csillagoztak minket (lekérhetjük a helyzetüket engedélykérés nélkül). */
    val trustedBy: Set<String> = emptySet(),
)

// ───────── PeerManager ─────────
/**
 * A szobák közvetlen kapcsolatai és a beérkező üzenetek feldolgozása.
 * Minden metódust a fő szálról kell hívni.
 */
class PeerManager(
    private val store: Store, private val transport: PeerTransport,
    private val onRoomClosed: (token: String, reason: String) -> Unit,   // "closed" | "kicked"
    private val onShareRequest: (deviceId: String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(PeerState(roster = store.loadRosters(), avatars = store.loadAvatars(), trustedBy = store.loadTrustedBy()))
    val state: StateFlow<PeerState> = _state.asStateFlow()

    /** Egy csatlakozott szoba: a kapcsolat és a benne lévő társak. */
    private class Joined(val room: PeerRoom, val joinedAt: Long = System.currentTimeMillis()) { val peers = mutableSetOf<String>() }
    private val joined = HashMap<String, Joined>()
    private val peerDevice = HashMap<String, String>()
    private val pendingLoc = HashMap<String, LocationMessage?>()
    private val pendingSet = HashSet<String>()
    private val roomDevices = HashMap<String, MutableSet<String>>()
    private val wantHello = HashMap<String, Long>()
    private val tries = HashMap<String, Int>()
    private var rooms: List<SavedRoom> = emptyList()
    private var deviceId: String? = null
    private var hello: HelloMessage? = null
    private var lastLoc: LocationMessage? = null
    private var meetingOn = false
    private var navOut: PeerNav? = null
    /** Az útvonal pontosan úgy, ahogy a fogadó dekódolja: a küldő ugyanezen jósol (DeadReckoning.kt). */
    @Volatile var sharedLine: List<LatLng> = emptyList()
        private set
    private var beats = 0
    private val nullTimers = mutableListOf<Runnable>()
    /** A gazda épp törölte a szobát: a kilépést kicsit késleltetjük, hogy az aláírt „close” üzenet még kimenjen a tagoknak. */
    private val closingUntil = HashMap<String, Long>()

    // ───────── Szívverés és őrkutya ─────────
    // ───────── „Nézem”-jelzés: ki nézi most a helyzetünket (pontos / takarékos mód) ─────────
    private var watchingOut = false
    private val watchers = HashMap<String, Long>()                   // eszköz → utolsó „nézem” jelzés ideje
    private val _watched = MutableStateFlow(false)
    /** Megosztás közben valaki épp nézi a helyzetünket (a társ appja előtérben van) – ilyenkor pontos, valós idejű mód. */
    val watched: StateFlow<Boolean> = _watched.asStateFlow()
    /** Takarékos módban a szívverés ritkábban küldi újra a helyzetet (a mobilrádió ne ébredjen 5 mp-enként). */
    @Volatile var economy = false
    /** Háttér (senki sem néz, nincs navigáció): ritkuló jelentkezés a reléken, a CPU alhat (WebRtcTransport). */
    var relaxed = false
        set(v) { if (field != v) { field = v; transport.setRelaxed(v) } }
    /** Ébresztőből (a szolgáltatás 4 percenként hívja, ha a CPU alhat): relékapcsolatok frissítése, jelentkezés. */
    fun keepAlive() = transport.keepAlive()

    /** Az app előtérbe került / háttérbe ment: a társak ebből tudják, hogy érdemes-e valós időben küldeniük. */
    /**
     * Nézzük-e most a társakat (előtérben az app ÉS be van kapcsolva a képernyő). Ha nem, a függő helyzetkérések is megszűnnek –
     * csak nyitott appal lehet lekérni; visszatéréskor a kijelölt társat a térkép kéri újra (MapScreen).
     */
    fun setWatching(on: Boolean) {
        if (watchingOut == on) return
        watchingOut = on
        transport.setLooking(on)
        if (!on) { pendingAsks.clear(); askedAt.clear(); transport.setAsks(emptySet()) }
        sendWatch()
    }
    /** Kiket nézünk valójában (a térképen látszanak / követjük / nyitva a buborékuk); null: mindenkit (nincs térkép). */
    private var focus: Set<String>? = null
    /**
     * Csak az kap „nézem” jelzést, aki a képen van: a többiek takarékos módban maradnak (a jelölőjük nem látszik, a pontosság
     * nem számít). Amint valaki a képre kerül, azonnal megkapja, és pontosra vált.
     */
    fun setFocus(devices: Set<String>?) {
        if (focus == devices) return
        focus = devices
        pushFocus()
        if (watchingOut) sendWatch()
    }
    /** Kapjon-e „nézem” jelzést a társ: ha nézünk, és ő a képen van / nem ismerjük még a helyzetét / most kértük le. */
    private fun wantsWatch(peerId: String): Boolean {
        if (!watchingOut) return false
        val f = focus ?: return true
        val dev = peerDevice[peerId] ?: return true           // még ismeretlen: inkább nézzük
        // Akinek nem ismerjük a helyzetét, az nem lehet a képen: nézzük, hogy (ha megoszt) megkapjuk – nem megosztónál a nézés hatástalan
        if (_state.value.people[dev]?.points.isNullOrEmpty()) return true
        // Akitől épp helyzetet kértünk, azt nézzük (még nincs a képen, de a válaszát látni akarjuk)
        return dev in f || System.currentTimeMillis() - (askedAt[dev] ?: 0L) < ASK_PENDING_MS
    }
    /** A „nézem” állapot kiküldése társanként (igaz / hamis). */
    private fun sendWatch() {
        for ((_, j) in joined) {
            val (yes, no) = j.peers.partition { wantsWatch(it) }
            if (yes.isNotEmpty()) j.room.send("watch", true, yes)
            if (no.isNotEmpty()) j.room.send("watch", false, no)
        }
    }
    /** A lejárt nézések törlése; néz-e minket most valaki (lekérésnél csak a lekérő számít). */
    private fun refreshWatched() {
        val now = System.currentTimeMillis()
        watchers.entries.removeAll { now - it.value > WATCH_TTL_MS }
        // Lekérés közben csak a lekérők nézése számít (a többiek úgysem kapják a helyzetet)
        val any = watchers.keys.any { allowed(it) }
        _watched.value = any
        if (any) lastWatchedAt = now
    }
    /** Mikor nézte utoljára valaki a helyzetünket (0: még nem ebben a futásban). */
    @Volatile var lastWatchedAt = 0L
    fun sinceViewerMs(): Long = if (lastWatchedAt == 0L) -1L else System.currentTimeMillis() - lastWatchedAt

    /**
     * Könnyű ellenőrzés mélyalvásból: él-e már kapcsolat, vagy jelentkezik-e valaki a szobáinkban (windowMs-on belül)?
     * Igaz → érdemes teljesen felébredni; hamis → vissza az alvásba. A hívó szálon (main) kapja meg az eredményt.
     */
    fun lightCheck(windowMs: Long, done: (Boolean) -> Unit) {
        // Találat csak akkor, ha valaki NÉZ (nem elég, hogy él a kapcsolat vagy jelen van a szobában): különben feleslegesen ébrednénk
        refreshWatched()
        if (_watched.value) { done(true); return }
        val tokens = joined.keys.toList()
        if (tokens.isEmpty()) { done(false); return }
        val closers = mutableListOf<() -> Unit>()
        var finished = false
        fun finish(found: Boolean) = main.post {
            if (finished) return@post
            finished = true
            closers.forEach { runCatching { it() } }
            done(found)
        }
        for (t in tokens) closers.add(transport.peek(t, deviceId) { finish(true) })
        // Kapcsolódó néző a csatornán jelez („watch”): az ablak alatt ezt is figyeljük
        val poll = object : Runnable { override fun run() { if (finished) return; refreshWatched(); if (_watched.value) finish(true) else main.postDelayed(this, 1000) } }
        main.postDelayed(poll, 1000)
        main.postDelayed({ finish(false) }, windowMs)
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            val latest = lastLoc
            beats++
            // Amíg nézzük, 5 mp-enként megerősítjük – csak annak, aki a képen van (a többiek nézése 20 mp alatt lejár)
            if (watchingOut) for ((_, j) in joined) j.peers.filter { wantsWatch(it) }.takeIf { it.isNotEmpty() }?.let { j.room.send("watch", true, it) }
            refreshWatched()
            if (focus != null && beats % 2 == 0) pushFocus()
            if (pendingAsks.entries.removeAll { System.currentTimeMillis() - it.value > ASK_PENDING_MS }) transport.setAsks(pendingAsks.keys.toSet())
            // Ismétlés csak a nézőknek (aki nem néz, annak nem küldünk)
            if (latest != null && freshLocation(latest, System.currentTimeMillis()) != null && (!economy || beats % 6 == 0))
                for ((t, j) in joined) watcherTargets(t, j).takeIf { it.isNotEmpty() }?.let { j.room.send("loc", latest.toJson(), it) }
            if (meetingOn) for ((t, j) in joined) sendToViewers(t, j, "meet", true)   // az elveszett jelzés pótlása
            // A navigáció (útvonal is) 30 mp-enként újra kimegy: a később csatlakozók és az elveszett üzenetek miatt
            if (navOut != null && lastLoc != null && beats % 6 == 0) for ((t, j) in joined) watcherTargets(t, j).takeIf { it.isNotEmpty() }?.let { j.room.send("nav", navOut!!.toJson(), it) }
            main.postDelayed(this, 5000)
        }
    }
    private val watchdog = object : Runnable { override fun run() { reconnectStalled(false); main.postDelayed(this, 15000) } }
    init { main.postDelayed(heartbeat, 5000); main.postDelayed(watchdog, 15000) }

    // ───────── Kizárások, névsor, számlálók ─────────
    /** A kizárások gyorsítótára (a szívverés 5 mp-enként, társanként kérdezi; ne olvassuk minden alkalommal a tárolót). */
    private var kickedCache: Set<String>? = null
    /** A kizárt tagok (szoba/eszköz) halmaza (gyorsítótárazva). */
    private fun kicked(): Set<String> = kickedCache ?: store.loadControls().filter { it.kind == "kick" && it.target != null }
        .map { "${it.token}/${it.target}" }.toSet().also { kickedCache = it }
    /** Ki van-e zárva az eszköz a szobából. */
    private fun isKicked(token: String, dev: String) = "$token/$dev" in kicked()
    /** Gazdai művelet megjegyzése (a kizárás-gyorsítótár frissül). */
    private fun remember(c: RoomControl) { store.rememberControl(c); kickedCache = null }

    /** Tagnévsor módosítása és mentése. */
    private fun updateRoster(change: (Rosters) -> Rosters) {
        val cur = _state.value.roster; val next = change(cur)
        if (next === cur || next == cur) return
        store.saveRosters(next)
        val members = next.values.flatten().map { it.deviceId }.toSet()
        val av = keepAvatars(_state.value.avatars, members)
        if (av != _state.value.avatars) store.saveAvatars(av)
        _state.update { it.copy(roster = next, avatars = av) }
    }
    /** Profilképek módosítása és mentése. */
    private fun updateAvatars(change: (Avatars) -> Avatars) {
        val cur = _state.value.avatars; val next = change(cur)
        if (next == cur) return
        store.saveAvatars(next); _state.update { it.copy(avatars = next) }
    }

    /** Szobánkénti társ-számok frissítése a felületnek. */
    private fun refreshCounts() {
        val counts = HashMap<String, Int>(); val members = HashMap<String, List<String>>()
        for ((token, j) in joined) {
            counts[token] = j.peers.size
            members[token] = j.peers.mapNotNull { peerDevice[it] }.filter { !isKicked(token, it) }.distinct()
        }
        _state.update { it.copy(roomPeers = counts, roomMembers = members) }
    }
    /** Bent van-e a társ bármelyik szobában. */
    private fun peerInAnyRoom(peerId: String) = joined.values.any { peerId in it.peers }

    /**
     * Csak azonosított (hello-t küldött) és nem eltávolított társak kapnak helyzetet / kérést.
     * Az átvitel cél nélküli küldése minden nyitott csatornára menne – a kizárt vagy még ismeretlen félre is.
     */
    private fun viewers(token: String, j: Joined): List<String> =
        j.peers.filter { pid -> peerDevice[pid]?.let { !isKicked(token, it) && allowed(it) } == true }

    // ───────── Lekérés (kikapcsolt megosztás mellett, csillagozott társnak) ─────────
    /** null: mindenki kapja a helyzetet (bekapcsolt megosztás); különben csak ezek az eszközök (lekérés közben). */
    @Volatile var audience: Set<String>? = null
        set(v) { field = v; refreshWatched() }
    /** Megkaphatja-e a helyzetet (lekérés közben csak a lekérő). */
    private fun allowed(dev: String) = audience?.contains(dev) ?: true
    /** Épp nézi-e a helyzetünket ez az eszköz (a lekérés addig tart). */
    fun isWatchedBy(dev: String): Boolean { refreshWatched(); return watchers.containsKey(dev) }
    /** A lekérés véget ért ennél a társnál: ő „megosztás leállt” jelzést kap, a többiek lekérése marad. */
    fun endAudience(dev: String) {
        for ((token, j) in joined) j.peers.filter { peerDevice[it] == dev && !isKicked(token, dev) }.takeIf { it.isNotEmpty() }?.let { j.room.send("loc", (null as LocationMessage?).toJson(), it) }
        val left = (audience ?: return) - dev
        audience = left
        if (left.isEmpty()) lastLoc = null
    }

    /** Küldés a szoba minden (nem kizárt, engedett) tagjának. */
    private fun sendToViewers(token: String, j: Joined, action: String, data: Any?) {
        val targets = viewers(token, j)
        if (targets.isNotEmpty()) j.room.send(action, data, targets)
    }

    // ───────── Szobák: szinkron, belépés, társ érkezése / távozása ─────────
    /** Szobák, saját azonosító és profil összehangolása: hiányzó szobák csatlakoznak, megszűntek kilépnek. */
    fun sync(newRooms: List<SavedRoom>, device: String?, profile: LocalProfile?) {
        rooms = newRooms; deviceId = device; transport.setSelf(device)
        val oldHello = hello
        hello = if (profile != null && device != null) HelloMessage(device, profile.name, profile.avatar) else null
        if (hello == null) { for (t in joined.keys.toList()) leaveRoom(t, true); return }
        val wanted = newRooms.map { it.token }.toSet()
        val now = System.currentTimeMillis()
        for (t in joined.keys.toList()) if (t !in wanted) {
            val wait = (closingUntil.remove(t) ?: 0L) - now
            if (wait > 0) main.postDelayed({ if (rooms.none { it.token == t }) leaveRoom(t, true) }, wait) else leaveRoom(t, true)
        }
        for (t in wanted) if (t !in joined) joinRoom(t)
        if (oldHello != null && oldHello != hello) for (j in joined.values) j.room.send("hello", hello!!.toJson(), j.peers.toList())
    }

    /** Csatlakozás egy szobához (eseménykezelőkkel). */
    private fun joinRoom(token: String) {
        val holder = arrayOfNulls<Joined>(1)
        val room = runCatching {
            transport.join(token, object : RoomListener {
                override fun onPeerJoin(peerId: String) { main.post { holder[0]?.let { peerJoined(token, it, peerId) } } }
                override fun onPeerLeave(peerId: String) { main.post { holder[0]?.let { peerLeft(token, it, peerId) } } }
                override fun onMessage(action: String, data: Any?, peerId: String) { main.post { holder[0]?.let { handle(token, it, action, data, peerId) } } }
                override fun onError(message: String) { main.post { _state.update { it.copy(connectIssues = it.connectIssues + 1) } } }
            })
        }.getOrElse { _state.update { s -> s.copy(connectIssues = s.connectIssues + 1) }; return }
        val j = Joined(room); holder[0] = j; joined[token] = j
        refreshCounts()
    }

    /** Új társ a szobában: bemutatkozás (hello), őrkutya-nullázás. */
    private fun peerJoined(token: String, j: Joined, peerId: String) {
        j.peers.add(peerId); tries.remove(token); refreshCounts()
        // Helyzetet csak a hello (azonosítás és kizárás-ellenőrzés) után küldünk: lásd introduce().
        hello?.let { j.room.send("hello", it.toJson(), listOf(peerId)) }
        // A gazda aláírt eltávolításait továbbadjuk: a lemaradt tagok (és az eltávolított) is értesülnek.
        store.loadControls().filter { it.kind == "kick" && it.token == token }.takeLast(20).forEach { j.room.send("ctrl", it.toJson(), listOf(peerId)) }
    }

    /** Az azonosított, nem kizárt társ megkapja a legutóbbi helyzetet és a „Találjanak el” jelzést. */
    private fun introduce(j: Joined, peerId: String) {
        val now = System.currentTimeMillis()
        val dev = peerDevice[peerId]
        if (dev == null || allowed(dev)) {
            val a = announcement(lastLoc, now)
            if (a is Announcement.Send) j.room.send("loc", a.msg.toJson(), listOf(peerId))
            // Gyors ébredés: a régebbi (de fél óránál frissebb) utolsó helyzet is azonnal kimegy – a néző a korával együtt látja,
            // amíg a friss GPS-pont meg nem érkezik (1–3 mp)
            else lastLoc?.takeIf { now - it.t <= STALE_INTRO_MS }?.let { j.room.send("loc", it.toJson(), listOf(peerId)) }
        }
        // A csillag állapota mindig (igaz / hamis is): a közben visszavont csillag se maradjon „lekérhető” a társnál
        if (dev != null) j.room.send("trust", dev in trustOut, listOf(peerId))
        if (dev != null && pendingAsks.remove(dev) != null) { j.room.send("ask", true, listOf(peerId)); transport.setAsks(pendingAsks.keys.toSet()) }
        if (dev != null && !allowed(dev)) { if (wantsWatch(peerId)) j.room.send("watch", true, listOf(peerId)); return }
        if (meetingOn) j.room.send("meet", true, listOf(peerId))
        navOut?.let { if (lastLoc != null) j.room.send("nav", it.toJson(), listOf(peerId)) }
        if (wantsWatch(peerId)) j.room.send("watch", true, listOf(peerId))
    }

    /** Társ kilépett: ha egyik szobában sincs, offline lesz. */
    private fun peerLeft(token: String, j: Joined, peerId: String) {
        peerDevice[peerId]?.let { dev -> updateRoster { touchMember(it, token, dev, System.currentTimeMillis()) } }
        j.peers.remove(peerId); pendingLoc.remove(peerId); pendingSet.remove(peerId); refreshCounts()
        if (peerInAnyRoom(peerId)) return
        val dev = peerDevice.remove(peerId); wantHello.remove(peerId)
        dev?.let { watchers.remove(it); refreshWatched() }
        if (dev != null) _state.update { s -> s.people[dev]?.let { s.copy(people = s.people + (dev to it.copy(online = false, meeting = false, nav = null))) } ?: s }
    }

    // ───────── Bejövő üzenetek ─────────
    private fun handle(token: String, j: Joined, action: String, data: Any?, peerId: String) {
        peerDevice[peerId]?.let { heardAt[it] = System.currentTimeMillis() }
        when (action) {
            "hello" -> {
                if (peerId !in j.peers) return
                val h = parseHello(data) ?: return
                if (h.deviceId == deviceId) return
                if (isKicked(token, h.deviceId)) { j.peers.remove(peerId); j.room.disconnect(peerId); refreshCounts(); return }
                val known = peerDevice[peerId] == h.deviceId
                peerDevice[peerId] = h.deviceId
                updateRoster { upsertMember(it, token, h.deviceId, h.name, System.currentTimeMillis(), deviceId) }
                // Reléken átjött hello: a profilkép a méretkorlát miatt nem fért bele – a korábbi marad
                val noAvatar = (data as? JSONObject)?.optBoolean("noav") == true
                if (!noAvatar && _state.value.roster[token]?.any { it.deviceId == h.deviceId } == true) updateAvatars { setAvatar(it, h.deviceId, h.avatar) }
                roomDevices.getOrPut(token) { mutableSetOf() }.add(h.deviceId)
                _state.update { s -> val p = s.people[h.deviceId] ?: RemotePerson(h.deviceId); s.copy(people = s.people + (h.deviceId to p.copy(name = h.name, avatar = if (noAvatar) p.avatar ?: s.avatars[h.deviceId] else h.avatar, online = true))) }
                refreshCounts()
                if (h.want) hello?.let { j.room.send("hello", it.toJson(), listOf(peerId)) }
                if (!known) introduce(j, peerId)
                if (peerId in pendingSet) { val pend = pendingLoc.remove(peerId); pendingSet.remove(peerId); applyLocation(h.deviceId, pend) }
            }
            "loc" -> {
                if (peerId !in j.peers) return
                val parsed = parseLocation(data) as? ParsedLoc.Ok ?: return
                val dev = peerDevice[peerId]
                if (dev == null) {
                    pendingLoc[peerId] = parsed.msg; pendingSet.add(peerId)
                    val now = System.currentTimeMillis()
                    val h = hello
                    if (h != null && now - (wantHello[peerId] ?: 0) > 4000) { wantHello[peerId] = now; j.room.send("hello", h.copy(want = true).toJson(), listOf(peerId)) }
                    return
                }
                applyLocation(dev, parsed.msg)
            }
            "ctrl" -> {
                val c = parseRoomControl(data) ?: return
                val saved = rooms.firstOrNull { it.token == token }
                if (c.token != token || saved?.ownerKey == null) return
                if (!verifyRoomControl(c, saved.ownerKey)) return
                if (c.kind == "close") { updateRoster { dropRoster(it, token) }; onRoomClosed(token, "closed") }
                else if (c.target == deviceId) { remember(c); updateRoster { dropRoster(it, token) }; onRoomClosed(token, "kicked") }
                else if (c.target != null) { remember(c); dropDevice(token, c.target) }
            }
            "dep" -> {
                // Egy társ elindult (az ő telefonja ismerte fel): értesítés, időponttal; az ismétlések egyszer számítanak
                val o = data as? JSONObject ?: return
                val dev = o.optString("dev"); val t = o.optLong("t")
                if (dev.isEmpty() || dev == deviceId || t <= 0 || isKicked(token, dev)) return
                if (t <= (seenDeps[dev] ?: 0L)) return                  // ismétlés vagy régebbi indulás: már jeleztük
                seenDeps[dev] = t
                val name = o.optString("name").ifEmpty { _state.value.people[dev]?.name ?: "Valaki" }
                departures.tryEmit(Triple(dev, name, t))
            }
            "ask" -> {
                if (peerId !in j.peers || !parseShareRequest(data)) return
                val dev = peerDevice[peerId] ?: return
                // A válasz (mi történt) visszamegy a kérőnek: elindult / engedélyt kértünk / már megosztjuk / nincs engedély
                val st = askResponder?.invoke(dev) ?: run { onShareRequest(dev); "ask" }
                j.room.send("askr", st, listOf(peerId))
            }
            "askr" -> {
                val dev = peerDevice[peerId] ?: return
                (data as? String)?.let { askReplies.tryEmit(dev to it) }
            }
            "trust" -> {
                // A társ csillagozott (vagy visszavonta): innen tudjuk, hogy engedélykérés nélkül lekérhetjük
                val dev = peerDevice[peerId] ?: return
                val on = data == true
                val cur = _state.value.trustedBy
                val next = if (on) cur + dev else cur - dev
                if (next != cur) { _state.update { it.copy(trustedBy = next) }; store.saveTrustedBy(next) }
            }
            "nav" -> {
                if (peerId !in j.peers) return
                val n = parseNav(data).getOrElse { return }
                val dev = peerDevice[peerId] ?: return
                _state.update { s -> val p = s.people[dev] ?: return@update s; s.copy(people = s.people + (dev to p.copy(nav = n))) }
            }
            "watch" -> {
                if (peerId !in j.peers) return
                val dev = peerDevice[peerId] ?: return
                if (isKicked(token, dev)) return                        // kizárt társ nem kapja a helyzetünket, nem is „néz”
                if (data == true) watchers[dev] = System.currentTimeMillis() else watchers.remove(dev)
                refreshWatched()
            }
            "meet" -> {
                if (peerId !in j.peers) return
                val on = parseMeetFlag(data) ?: return
                val dev = peerDevice[peerId] ?: return   // ismeretlen eszköz: a következő (5 mp-es) újraközlés már megérkezik
                _state.update { s -> val p = s.people[dev] ?: return@update s; if (p.meeting == on) s else s.copy(people = s.people + (dev to p.copy(meeting = on))) }
            }
        }
    }

    /** Bejövő helyzet alkalmazása (nyomvonal, sebesség, megállás, hely); null: már nem oszt meg. */
    private fun applyLocation(dev: String, m: LocationMessage?) {
        _state.update { s ->
            val p = s.people[dev] ?: RemotePerson(dev)
            val next: RemotePerson = if (m == null) p.copy(sharing = false, online = true, points = emptyList(), at = null, heading = null, since = null, measurementAt = null, transport = null, meeting = false, nav = null, place = null, stay = null, prevStay = null)
            else {
                val now = System.currentTimeMillis()
                if (p.measurementAt != null && m.t < p.measurementAt) return@update s
                // A küldő órájáról a sajátunkra
                val visit = m.place?.let { v -> v.copy(since = now - (m.t - v.since), left = v.left?.let { now - (m.t - it) }) }
                /** A küldő órájáról a sajátunkra. */
                fun local(v: hu.ourplace.app.domain.StayInfo?) = v?.copy(since = now - (m.t - v.since), left = v.left?.let { now - (m.t - it) })
                val stay = local(m.stay); val prevStay = local(m.prev)
                // Közlekedés: parkoló társnál nincs jármű, és a régen ismert mód sem ragad be (a régebbi appverziók ellen is véd)
                val stopped = m.stoppedSince ?: m.stay?.since?.takeIf { m.speed == 0.0 }
                val mode = hu.ourplace.app.domain.receivedTransport(m.transport, p.transport, p.at?.let { now - it }, stopped?.let { m.t - it })
                if (!acceptMeasurement(p.measurementAt, m)) p.copy(online = true, heading = m.heading ?: p.heading, battery = m.battery ?: p.battery, transport = mode, stoppedSince = m.stoppedSince ?: p.stoppedSince, place = visit ?: p.place,
                    stay = stay ?: p.stay, prevStay = prevStay ?: p.prevStay)
                else {
                    val age = maxOf(0L, now - m.t)
                    p.copy(sharing = true, online = true, points = appendTrackPoint(p.points, TrackPoint(m.lat, m.lng, now - age), now),
                        speed = m.speed, acc = m.acc, at = now - age, measurementAt = m.t, heading = m.heading, battery = m.battery ?: p.battery,
                        since = if (m.since != null) now - (m.t - m.since) else p.since ?: now, transport = mode, stoppedSince = m.stoppedSince, place = visit,
                        stay = stay, prevStay = prevStay)
                }
            }
            s.copy(people = s.people + (dev to next))
        }
    }

    // ───────── Eltávolítás, kilépés, újracsatlakozás ─────────
    private fun dropDevice(token: String, dev: String) {
        updateRoster { removeMember(it, token, dev) }
        val j = joined[token] ?: return
        roomDevices[token]?.remove(dev)
        for (pid in j.peers.toList()) if (peerDevice[pid] == dev) { j.peers.remove(pid); j.room.disconnect(pid) }
        val elsewhere = peerDevice.any { (pid, d) -> d == dev && peerInAnyRoom(pid) }
        if (!elsewhere) _state.update { it.copy(people = it.people - dev) }
        refreshCounts()
    }

    /** Kilépés egy szobából (removePeople: a társak törlése is). */
    private fun leaveRoom(token: String, removePeople: Boolean) {
        val j = joined.remove(token) ?: return
        runCatching { j.room.leave() }
        val devs = HashSet<String>(roomDevices.remove(token) ?: emptySet())
        for (pid in j.peers) peerDevice[pid]?.let(devs::add)
        val stillThere = { d: String -> roomDevices.values.any { d in it } || peerDevice.any { (pid, dd) -> dd == d && peerInAnyRoom(pid) } }
        val gone = devs.filter { !stillThere(it) }
        for (pid in j.peers) if (!peerInAnyRoom(pid)) { peerDevice.remove(pid); pendingLoc.remove(pid); pendingSet.remove(pid); wantHello.remove(pid) }
        if (gone.isNotEmpty()) _state.update { s ->
            val m = s.people.toMutableMap()
            for (d in gone) { val p = m[d] ?: continue; if (removePeople) m.remove(d) else m[d] = p.copy(online = false) }
            s.copy(people = m)
        }
        refreshCounts()
    }

    /** Elakadt szobák újracsatlakoztatása visszalépéssel (háttérbe kerülés, hálózatváltás után). */
    private fun reconnectStalled(force: Boolean) {
        val now = System.currentTimeMillis()
        for ((token, j) in joined.entries.toList()) {
            if (j.peers.isNotEmpty()) { tries.remove(token); continue }
            val t = tries[token] ?: 0
            val wait = if (force) 8000L else minOf(30_000L * (1L shl t), 180_000L)
            if (now - j.joinedAt < wait) continue
            tries[token] = t + 1
            leaveRoom(token, false); joinRoom(token)
        }
    }

    /** Alkalmazás előtérbe lépésekor / hálózat visszatérésekor. */
    fun wake() {
        val a = announcement(lastLoc, System.currentTimeMillis())
        for ((t, j) in joined) {
            hello?.let { j.room.send("hello", it.toJson(), j.peers.toList()) }
            if (a is Announcement.Send) sendToViewers(t, j, "loc", a.msg.toJson())
            if (meetingOn) sendToViewers(t, j, "meet", true)
            navOut?.let { if (lastLoc != null) sendToViewers(t, j, "nav", it.toJson()) }
        }
        reconnectStalled(true)
    }

    // ───────── Kimenő: helyzet, „Találjanak el”, gazdai műveletek, kérések ─────────
    /** @param toAll hamis: csak azoknak, akik épp néznek (élő küldés); igaz: mindenkinek (esemény: indulás / megállás, leállás). */
    /** A legutóbbi helyzet megjegyzése küldés nélkül (senki sem néz): a csatlakozó / most néző társ azonnal ezt kapja. */
    fun remember(m: LocationMessage) { lastLoc = m }
    /** Megy-e most a helyzetünk (megosztás vagy lekérés): a néző jelentkezésére csak ilyenkor válaszolunk azonnal a reléken. */
    fun setLive(on: Boolean) = transport.setLive(on)
    /** Helyzet küldése: csak a nézőknek (toAll = hamis), vagy mindenkinek (leállás). */
    fun sendLocation(m: LocationMessage?, toAll: Boolean = true) {
        lastLoc = m
        nullTimers.forEach(main::removeCallbacks); nullTimers.clear()
        if (m == null || toAll) broadcast(m) else for ((t, j) in joined) watcherTargets(t, j).takeIf { it.isNotEmpty() }?.let { j.room.send("loc", m.toJson(), it) }
        // A „megosztás leállt” jelzés elveszhet: röviden megismételjük, amíg a megosztás ki van kapcsolva.
        if (m == null) for (ms in longArrayOf(1500, 5000)) {
            val r = Runnable { if (lastLoc == null) broadcast(null) }
            nullTimers.add(r); main.postDelayed(r, ms)
        }
    }
    /**
     * Lekérésre a válasz azonnal a lekérőnek (a „nézem” jelzése még úton lehet, ezért nem várunk rá); a szívverés ismétli,
     * amíg friss és néz. Csak a lekérők kapják (audience).
     */
    fun sendPulled(m: LocationMessage) {
        lastLoc = m
        val aud = audience ?: return
        for ((token, j) in joined) j.peers.filter { pid -> peerDevice[pid]?.let { it in aud && !isKicked(token, it) } == true }
            .takeIf { it.isNotEmpty() }?.let { j.room.send("loc", m.toJson(), it) }
    }
    /** Helyzet mindenkinek minden szobában. */
    private fun broadcast(m: LocationMessage?) { for ((t, j) in joined) sendToViewers(t, j, "loc", m.toJson()) }
    /** Akik épp néznek (a „nézem” jelzésük él): csak nekik megy az élő helyzet és az ismétlés. */
    private fun watcherTargets(token: String, j: Joined): List<String> = System.currentTimeMillis().let { now -> viewers(token, j).filter { pid -> peerDevice[pid]?.let { d -> watchers[d]?.let { now - it <= WATCH_TTL_MS } } == true } }

    /** Navigáció: a szobatársak látják az úticélt, az érkezést és az útvonalat (csak bekapcsolt megosztás mellett). null = vége. */
    fun sendNav(n: PeerNav?) {
        val was = navOut; navOut = n
        if (n == null) sharedLine = emptyList()
        if (n == null && was == null) return
        if (n != null && lastLoc == null) return          // megosztás nélkül a társak nem látják
        if (n != null) sharedLine = decodePolyline(encodePolyline(n.line, 5), 5)
        for ((t, j) in joined) sendToViewers(t, j, "nav", n?.toJson() ?: JSONObject.NULL)
    }

    /** „Találjanak el hozzám”: a szobatársak látják, hogy a helyzetemhez vezető utat kérhetik. */
    fun setMeeting(on: Boolean) {
        meetingOn = on
        for ((t, j) in joined) sendToViewers(t, j, "meet", on)
    }


    /** Aláírt tulajdonosi művelet elküldése és helyi alkalmazása. */
    fun sendControl(c: RoomControl) {
        if (c.kind == "kick" && c.target == deviceId) return
        // A kizárt fél is megkapja (így tudja, hogy kikerült), a kapcsolatot utána bontjuk.
        joined[c.token]?.takeIf { it.peers.isNotEmpty() }?.let {
            it.room.send("ctrl", c.toJson(), it.peers.toList())
            if (c.kind == "close") closingUntil[c.token] = System.currentTimeMillis() + 800
        }
        main.postDelayed({
            if (c.kind == "kick" && c.target != null) { remember(c); dropDevice(c.token, c.target) }
        }, 400)
    }

    /** Egy szoba tagnévsorának törlése. */
    fun forgetRoom(token: String) = updateRoster { dropRoster(it, token) }
    /** Egy tag törlése a névsorból. */
    fun forgetMember(token: String, dev: String) = updateRoster { removeMember(it, token, dev) }

    /**
     * Helyzetkérés: ha elérhető, azonnal megy; ha nem (alszik a telefonja), a kérés 60 mp-ig a jelentkezésünkben („hi”) utazik,
     * így az alvó telefon is felébred rá, és a kapcsolat felépülésekor megkapja. Igaz: elküldve vagy úton van.
     */
    fun requestShare(dev: String): Boolean {
        val at = System.currentTimeMillis()
        askedAt[dev] = at
        var sent = false
        for ((token, j) in joined) {
            val targets = j.peers.filter { peerDevice[it] == dev && !isKicked(token, dev) }
            if (targets.isEmpty()) continue
            j.room.send("ask", true, targets); sent = true
        }
        if (!sent) pendingAsks[dev] = System.currentTimeMillis()
        transport.setAsks(pendingAsks.keys + dev)        // a relén is jelezzük: ha a közvetlen kapcsolat csendben elhalt, a társ ott válaszol
        // Ha 4 mp alatt semmi sem jön tőle, a közvetlen kapcsolat valószínűleg csendben megszakadt (alvás, hálózatváltás után
        // „nyitottnak” látszik, de elnyeli az üzeneteket): bontjuk, és a kérést a reléken át újra küldjük
        if (sent) main.postDelayed({
            transport.setAsks(pendingAsks.keys.toSet())
            if ((heardAt[dev] ?: 0L) >= at || askedAt[dev] != at) return@postDelayed
            for ((token, j) in joined) {
                val targets = j.peers.filter { peerDevice[it] == dev && !isKicked(token, dev) }
                if (targets.isEmpty()) continue
                targets.forEach { j.room.suspect(it) }
                main.postDelayed({ if (targets.any { it in j.peers }) j.room.send("ask", true, targets) }, 300)
            }
            // Alvó telefon: a relékapcsolata épp újraépülhet, ezért a kérést még kétszer megismételjük, ha továbbra sem szól
            for (ms in longArrayOf(9_000, 24_000)) main.postDelayed({
                if ((heardAt[dev] ?: 0L) >= at || askedAt[dev] != at) return@postDelayed
                for ((token, j) in joined) j.peers.filter { peerDevice[it] == dev && !isKicked(token, dev) }.takeIf { it.isNotEmpty() }?.let { j.room.send("ask", true, it) }
            }, ms)
        }, ASK_CHECK_MS)
        return sent || joined.isNotEmpty()
    }
    /** Mikor jött utoljára bármi az eszköztől (a kérésre adott válasz figyeléséhez). */
    private val heardAt = HashMap<String, Long>()
    private val pendingAsks = HashMap<String, Long>()
    /** Ennyi idő után ellenőrizzük, jött-e bármi a lekért társtól (különben gyanús a közvetlen kapcsolat). */
    private val ASK_CHECK_MS = 4_000L
    // ───────── Csillagok és kérésválaszok ─────────
    /** A kérés fogadója: visszaadja, mi történt ("pull" | "ask" | "sharing" | "noperm" | "nobg"). */
    var askResponder: ((String) -> String)? = null
    /** Utólagos válasz egy kérésre (pl. a lekérés elindult, de nem jön GPS-pont: nincs „Mindig” engedély). */
    fun sendAskReply(dev: String, st: String) {
        for ((token, j) in joined) j.peers.filter { peerDevice[it] == dev && !isKicked(token, dev) }.takeIf { it.isNotEmpty() }?.let { j.room.send("askr", st, it) }
    }
    /**
     * A „hi”-ban jelzett fókusz: akiket a képen látunk, PLUSZ akiknek még nem ismerjük a helyzetét (őket nem láthatjuk a képen, amíg
     * nem küldenek – különben a megosztó társ sosem kerülne a térképre). A helyzetüket már ismert, de képen kívüli társak nem ébrednek.
     */
    private fun pushFocus() {
        val f = focus ?: run { transport.setFocus(null); return }
        val st = _state.value
        val known = st.people.filterValues { it.points.isNotEmpty() }.keys
        val members = joined.keys.flatMap { st.roster[it].orEmpty().map { e -> e.deviceId } } + st.people.keys
        transport.setFocus(f + members.filter { it != deviceId && it !in known })
    }
    /** Válasz a kérésünkre: (eszköz, állapot). */
    val askReplies = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    /** Akiket mi csillagoztunk: nekik jelezzük (csatlakozáskor és változáskor). */
    private var trustOut: Set<String> = emptySet()
    /** A csillagozottjaink átvétele; akiknél változott, jelzést kapnak. */
    fun setTrustOut(devs: Set<String>) {
        val changed = (devs - trustOut) + (trustOut - devs)
        trustOut = devs
        for ((token, j) in joined) for (pid in j.peers) { val d = peerDevice[pid] ?: continue; if (d in changed && !isKicked(token, d)) j.room.send("trust", d in devs, listOf(pid)) }
    }
    // ───────── Elindulás-jelzés ─────────
    /** Társ elindult: (eszköz, név, mikor) – az app értesítést ad róla. */
    val departures = MutableSharedFlow<Triple<String, String, Long>>(extraBufferCapacity = 8)
    private val seenDeps = HashMap<String, Long>()
    /**
     * Elindultunk (a saját telefonunk ismerte fel): minden szobatárs megkapja a reléken át, akkor is, ha alszik vagy épp nem
     * kapcsolódik. Az alvó telefon a relékapcsolatát 4 percenként frissíti, ezért 1 és 4 perc múlva megismételjük.
     */
    fun sendDeparture(at: Long) {
        val name = hello?.name ?: return; val dev = deviceId ?: return
        val d = JSONObject().put("dev", dev).put("name", name).put("t", at)
        val send = Runnable { for ((_, j) in joined) j.room.broadcastEvent("dep", d) }
        send.run()
        for (ms in longArrayOf(60_000, 240_000)) main.postDelayed(send, ms)
    }
    private val askedAt = HashMap<String, Long>()
    /** Egy társ nyomvonalának törlése (nálunk). */
    fun clearTrail(dev: String) = _state.update { s -> s.people[dev]?.let { s.copy(people = s.people + (dev to it.copy(points = clearTrackHistory(it.points)))) } ?: s }

    /** Lezárás: időzítők le, kilépés minden szobából. */
    fun shutdown() { main.removeCallbacks(heartbeat); main.removeCallbacks(watchdog); for (t in joined.keys.toList()) leaveRoom(t, true) }
}

/** Gyors ébredéskor ennél frissebb utolsó helyzet még kimegy (korjelzéssel látszik). */
const val STALE_INTRO_MS = 30 * 60_000L
/** Ennyi ideig utazik a helyzetkérés a jelentkezésben, ha a társ épp nem érhető el. */
const val ASK_PENDING_MS = 60_000L
