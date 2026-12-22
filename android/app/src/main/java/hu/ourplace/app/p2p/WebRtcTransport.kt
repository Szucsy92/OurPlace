// ══════════════════════════════════════════════════════════════════════════════
// WebRtcTransport.kt — WebRTC átvitel
//
// Közvetlen telefon–telefon adatcsatorna; a kisebb azonosítójú fél tesz ajánlatot, a jelzés a Nostr-reléken
// megy. Ha a közvetlen kapcsolat nem jön létre (pl. mobilneten, szolgáltatói NAT mögött), az üzenetek a reléken
// mennek át – ugyanazzal a szobakulccsal titkosítva, ritkítva (tartalék út, saját szerver nélkül).
//
// Részei:
//   • ICE-szerverek (STUN, opcionális TURN)
//   • Link – egy társ kapcsolata
//   • Takarékos jelentkezés (háttérben ritkuló „hi”), rövid ébrenlét bejövő jelzésre (10 mp csak teendőnél, különben 1,5 mp)
//   • A „hi” tartalma: néz-e (w), kiket (f), kitől kér helyzetet (a) – gyors ébredés csak megosztó telefonnál
//   • Room: bejelentkezés, takarítás, tartalék út a reléken (ritkítva), szóró esemény (pl. „elindult”)
//   • Pihentetés: ha egyik fél sem néz, a közvetlen kapcsolat (amely másodpercenként többször jelezne) lezárul, és csak a relé
//     marad; amint valamelyik app előtérbe kerül, a relén azonnal megy minden, a közvetlen kapcsolat közben újraépül
//   • Kapcsolatépítés (ajánlat, válasz, adatcsatorna)
//   • send / disconnect / leave
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.p2p

import android.content.Context
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Opcionális TURN-szerver (ha a közvetlen kapcsolat nem jön létre). */
data class TurnConfig(val urls: List<String>, val username: String?, val credential: String?)

/**
 * Közvetlen telefon–telefon kapcsolat: WebRTC adatcsatorna, jelzés Nostr-reléken. A kisebb azonosítójú fél ajánlatot tesz.
 * Minden callback a fő szálon érkezik.
 */
class WebRtcTransport(
    context: Context, private val relays: List<String>, private val turn: TurnConfig? = null,
) : PeerTransport {
    private val main = Handler(Looper.getMainLooper())
    private val http = defaultHttp()
    /** Relénként egy közös kapcsolat minden szobára és az ellenőrzésekre. */
    private val pool = RelayPool(relays, http)
    private val factory: PeerConnectionFactory
    private val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val rooms = ConcurrentHashMap.newKeySet<Room>()

    // ───────── Takarékos jelentkezés és rövid ébrenlét ─────────
    /** Háttérben (senki sem néz, nincs navigáció) a CPU alhat: a jelentkezés ritkul, bejövő jelzésre rövid ideig ébren marad. */
    @Volatile private var relaxed = false
    @Volatile private var looking = false
    @Volatile private var focus: Set<String>? = null
    override fun setLooking(on: Boolean) { if (looking == on) return; looking = on; if (on) main.post { rooms.forEach { it.unparkAll() } } else tellIdle() }
    /** Mi pihenünk-e: háttérben, senki sem néz minket, és mi sem nézünk senkit (ilyenkor nem kell közvetlen kapcsolat). */
    private fun idleSelf() = relaxed && !looking
    /** Pihenni kezdtünk: hamar megtudják a társak (a közvetlen kapcsolat ettől kezdve zárható). */
    private fun tellIdle() { main.postDelayed({ if (idleSelf()) rooms.forEach { it.announceNow(false) } }, 1_000) }
    override fun setFocus(devices: Set<String>?) { focus = devices }
    @Volatile private var selfDevice: String? = null
    @Volatile private var asks: Set<String> = emptySet()
    override fun setSelf(device: String?) { selfDevice = device }
    @Volatile private var live = false
    override fun setLive(on: Boolean) { live = on }
    override fun setAsks(devices: Set<String>) {
        val fresh = devices - asks
        asks = devices
        if (fresh.isNotEmpty()) main.post { rooms.forEach { it.announceNow(false) } }    // a kérés azonnal kimegy
    }
    /** A „hi” engem néz (vagy mindenkit) / tőlem kér helyzetet: azonnal válaszolni kell, nem várva a közvetlen kapcsolatra. */
    private fun wantsMe(s: JSONObject): Boolean {
        val me = selfDevice ?: return false
        fun has(key: String) = s.optJSONArray(key)?.let { a -> (0 until a.length()).any { a.optString(it) == me } } == true
        if (has("a")) return true
        if (!live || !s.optBoolean("w", false)) return false        // nem megosztó telefont a nézés nem ébreszt (nincs mit küldeni)
        return !s.has("f") || has("f")
    }
    /** Jelentkezés: néz-e most (w), és ha nem mindenkit, kiket (f) – a mélyalvó társ ebből dönti el, felébredjen-e; pihen-e (i). */
    private fun hi(selfId: String): JSONObject = JSONObject().put("t", "hi").put("from", selfId).put("w", looking).put("i", idleSelf())
        .apply { if (looking) focus?.let { put("f", JSONArray(it.toList())) }; if (looking) asks.takeIf { it.isNotEmpty() }?.let { put("a", JSONArray(it.toList())) } }
    override fun setRelaxed(on: Boolean) {
        if (relaxed == on) return
        relaxed = on
        if (!on) main.post { rooms.forEach { it.unparkAll(); it.announceNow(true) } } else tellIdle()
    }
    /**
     * Ébresztés után (ébresztő / alvás vége): a megszakadt relékapcsolatok újraépülnek, és minden szoba jelentkezik. A jelentkezést
     * a relé visszaigazolja: amelyiktől 4 mp alatt semmi sem jön, az alvás közben elhalt, és újracsatlakozik (pihenő társnál a
     * relé az egyetlen út, nem maradhat némán megszakadva).
     */
    override fun keepAlive() {
        pool.refreshStale(KEEPALIVE_STALE_MS)
        val at = System.currentTimeMillis()
        main.post { rooms.forEach { it.announceNow(false) } }
        if (rooms.isNotEmpty()) main.postDelayed({ pool.reconnectSilent(at) }, 4_000)
    }
    /** Bejövő jelzés alvó CPU mellett: a hálózati csomag felébreszti, de a feldolgozáshoz (kapcsolatépítés) ébren kell maradni. */
    private fun brief(ms: Long) {
        if (!relaxed) return
        runCatching { pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:signal").apply { setReferenceCounted(false) }.acquire(ms) }
    }

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    // ───────── ICE-szerverek ─────────
    private fun iceServers(): List<PeerConnection.IceServer> {
        val l = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.nextcloud.com:3478").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
        if (turn != null && turn.urls.isNotEmpty()) l += PeerConnection.IceServer.builder(turn.urls)
            .setUsername(turn.username ?: "").setPassword(turn.credential ?: "").createIceServer()
        return l
    }

    override fun join(token: String, listener: RoomListener): PeerRoom = Room(token, listener)

    override fun peek(token: String, self: String?, onSeen: () -> Unit): () -> Unit {
        // Mélyalvásból: a közös relékapcsolat (ha alvás közben megszakadt, újraépül) – nem nyit külön kapcsolatokat
        pool.refreshStale(KEEPALIVE_STALE_MS)
        val sig = NostrSignaling(pool, RoomCrypto(token)) { s ->
            if (s.optString("t") != "hi" || !s.optBoolean("w", true)) return@NostrSignaling   // régi kliens (nincs „w”): találat
            val f = s.optJSONArray("f")
            if (f == null || self == null || (0 until f.length()).any { f.optString(it) == self }) onSeen()
        }
        sig.start()
        return { sig.close() }
    }

    // ───────── Társ-kapcsolat és szoba ─────────
    private inner class Link(val peerId: String, val pc: PeerConnection, val startedAt: Long = System.currentTimeMillis()) {
        @Volatile var channel: DataChannel? = null
        @Volatile var open = false
        /** Mikor nyílt meg, és mikor jött rajta utoljára üzenet (a csendben megszakadt kapcsolat felismeréséhez). */
        @Volatile var openedAt = 0L; @Volatile var rxAt = 0L
        /** Mikor ment rajta utoljára üzenet; mikor egyeztek meg a felek a lezárásban (0 = nem). */
        @Volatile var txAt = 0L; @Volatile var parkAt = 0L
    }

    /** Ennyi csend után (és ennyi ideje nyitott kapcsolatnál) gyanús a közvetlen kapcsolat, ha a társ a reléken szól hozzánk. */
    private val SILENT_LINK_MS = 20_000L

    private inner class Room(token: String, val listener: RoomListener) : PeerRoom {
        private val selfId = java.util.UUID.randomUUID().toString().replace("-", "").take(24)
        private val crypto = RoomCrypto(token)
        private val links = ConcurrentHashMap<String, Link>()
        private val signaling = NostrSignaling(pool, crypto) { s -> brief(if (needsWork(s)) SIGNAL_AWAKE_MS else SIGNAL_QUICK_MS); main.post { onSignal(s) } }
        /**
         * Kell-e hosszabban (10 mp) ébren maradni a jelzés miatt: kapcsolatépítés (nekünk szóló ajánlat / válasz), üzenet (pl. kérés,
         * „elindult”), vagy olyan „hi”, amely miatt kapcsolódni / válaszolni kell (még nem kapcsolódó társ, vagy minket néz / tőlünk
         * kér). Egy már kapcsolódó társ rendszeres (pihenő telefonnál percenkénti) „hi”-jához egy pillanat elég – különben a két
         * pihenő telefon percenként 10 mp-re ébren tartaná egymás processzorát.
         */
        private fun needsWork(s: JSONObject): Boolean {
            val from = s.optString("from"); if (from.isEmpty() || from == selfId) return false
            return when (s.optString("t")) {
                // Két pihenő fél között nincs teendő (nem épül kapcsolat)
                "hi" -> s.optString("to", "").let { it.isEmpty() || it == selfId } && ((!linked(from) && !(idleSelf() && s.optBoolean("i"))) || wantsMe(s))
                "offer", "answer" -> s.optString("to", "") == selfId
                else -> true
            }
        }
        @Volatile private var left = false
        /** Kapcsolat nélküli egymás utáni jelentkezések száma (háttérben ettől ritkul: 4 → 8 → 16 → 32 → 60 mp). */
        private var quiet = 0
        private var lastHiReply = 0L
        private val announce = object : Runnable {
            override fun run() {
                if (left) return
                signaling.publish(hi(selfId))
                reap(); updateRelay(); offerPark()
                main.postDelayed(this, nextAnnounceMs())
            }
        }
        /** Előtérben: kapcsolat nélkül 4, kapcsolattal 12 mp. Háttérben: kapcsolattal 60 mp, nélküle fokozatosan ritkulva 60 mp-ig. */
        private fun nextAnnounceMs(): Long {
            val linked = links.values.any { it.open } || relayPeers.isNotEmpty()
            // Néző kapcsolattal: 8 mp (a mélyalvó társ 9 mp-es ellenőrző ablaka biztosan elkapja)
            if (!relaxed) { quiet = 0; return if (linked) (if (looking) 8_000 else 12_000) else 4_000 }
            // Csak pihenő társak: elég az ébresztő ritmusa (4 perc) – minden jelentkezés a másik telefont is felébreszti
            if (idleSelf() && parked.isNotEmpty() && links.isEmpty() && parked.containsAll(relayPeers)) return hu.ourplace.app.domain.KEEPALIVE_MS
            if (linked) return 60_000
            return minOf(60_000L, 4_000L shl minOf(quiet++, 4))
        }
        /** Azonnali jelentkezés (előtérbe lépés, ébresztés); reset: a ritkítás elölről indul. */
        fun announceNow(reset: Boolean) {
            if (left) return
            if (reset) quiet = 0
            main.removeCallbacks(announce); main.post(announce)
        }
        override val peers: Set<String> get() = links.values.filter { it.open }.map { it.peerId }.toSet() + relayPeers

        init { rooms.add(this); signaling.start(); main.postDelayed(announce, 1500) }

        private fun reap() {
            val now = System.currentTimeMillis()
            for (l in links.values) if (!l.open && now - l.startedAt > 25_000) drop(l.peerId, false)
        }

        // ───────── Tartalék út a reléken ─────────
        /** Kit láttunk mikor (bármilyen jelzése alapján), és mióta látjuk közvetlen kapcsolat nélkül. */
        private val seenAt = HashMap<String, Long>()
        private val unlinkedSince = HashMap<String, Long>()
        /** Akikkel a közvetlen kapcsolat nem jött létre: velük a reléken át megy minden üzenet. */
        private val relayPeers = LinkedHashSet<String>()
        private val lastOffer = HashMap<String, Long>()

        private fun linked(id: String) = links[id]?.open == true
        /** Akinek a hozzánk eljutó bemutatkozásunkból kimaradt a profilkép (a relé mérethatára miatt): közvetlen kapcsolatnál pótoljuk. */
        private val noAvatar = HashSet<String>()

        // ───────── Pihentetés ─────────
        /** Pihenő társak (⊂ relayPeers): egyikünk sem néz, közvetlen kapcsolat nincs, minden a relén megy. */
        private val parked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** A társ utolsó jelentkezése szerint pihen-e (a régi verziók sosem). */
        private val peerIdle = HashMap<String, Boolean>()

        /** Mindketten pihenünk-e ezzel a társsal. */
        private fun bothIdle(peerId: String) = idleSelf() && peerIdle[peerId] == true
        /** A társ a relés útra kerül, értesítés nélkül (nem „távozik”); ha közben felébredtünk, azonnal épül is újra a kapcsolat. */
        private fun toRelay(peerId: String) {
            val now = System.currentTimeMillis()
            relayPeers.add(peerId); parked.add(peerId); seenAt[peerId] = now; unlinkedSince[peerId] = now - RELAY_AFTER_MS; lastOffer.remove(peerId)
            if (!idleSelf()) unparkAll()
        }
        /** Régóta csendes közvetlen kapcsolatnál, ha mindketten pihenünk: javaslat a lezárására (a társ válaszára zárjuk). */
        private fun offerPark() {
            val now = System.currentTimeMillis()
            for (l in links.values) if (l.open && bothIdle(l.peerId) && now - maxOf(l.openedAt, l.rxAt, l.txAt) >= PARK_AFTER_MS)
                runCatching { l.channel?.send(DataChannel.Buffer(ByteBuffer.wrap(frame(PARK, "ask")), false)) }
        }
        /**
         * Lezárás egyeztetése a közvetlen csatornán: a kérésre csak pihenő fél válaszol igennel. A válasz után a kérő azonnal zár, a
         * válaszoló 2 mp múlva (hogy a válasz biztosan átérjen); a zárást egyik fél sem veszi távozásnak.
         */
        private fun onPark(link: Link, kind: String) {
            if (left || links[link.peerId] !== link) return
            // Az igenlő válasz után a társ mindenképp zár: mi is (ha közben felébredtünk, a toRelay rögtön újra kapcsolódik)
            if (kind == "ok") { link.parkAt = System.currentTimeMillis(); drop(link.peerId, true); return }
            if (!idleSelf()) return
            link.parkAt = System.currentTimeMillis()
            runCatching { link.channel?.send(DataChannel.Buffer(ByteBuffer.wrap(frame(PARK, "ok")), false)) }
            main.postDelayed({ if (!left && links[link.peerId] === link && idleSelf()) drop(link.peerId, true) }, 2_000)
        }
        /** Felébredtünk (előtér, nézés, navigáció): a pihenő társakkal azonnal épül a közvetlen kapcsolat, addig a relé visz mindent. */
        fun unparkAll() {
            if (left || parked.isEmpty()) return
            val now = System.currentTimeMillis()
            for (id in parked.toList()) {
                parked.remove(id); peerIdle.remove(id)
                seenAt[id] = now; unlinkedSince[id] = now - RELAY_AFTER_MS      // innen a szokásos idő alatt kell jelentkeznie
                if (selfId < id && !links.containsKey(id)) { lastOffer[id] = now; startOffer(id) }
            }
        }
        /** A tartalék út be- / kikapcsolása társanként: ha 20 mp alatt nem jött létre közvetlen kapcsolat, a reléken megyünk. */
        private fun updateRelay() {
            val now = System.currentTimeMillis()
            seenAt.entries.removeAll { (id, at) -> now - at > RELAY_TTL_MS && id !in relayPeers }
            for ((id, at) in seenAt.toList()) {
                if (linked(id)) { unlinkedSince.remove(id); relayPeers.remove(id); parked.remove(id); continue }
                // Pihenő társ: alvás közben ritkán hallunk felőle, ettől még elérhető
                if (id in parked) { if (now - at < PARK_TTL_MS) continue; parked.remove(id) }
                val since = unlinkedSince.getOrPut(id) { now }
                val want = now - at < RELAY_TTL_MS && now - since >= RELAY_AFTER_MS
                if (want && relayPeers.add(id)) listener.onPeerJoin(id)
                else if (!want && relayPeers.remove(id)) { seenAt.remove(id); unlinkedSince.remove(id); listener.onPeerLeave(id) }
            }
        }

        // Reléken küldött üzenetek ritkítása: helyzet legfeljebb 10 mp-enként (a legutolsó mindig kimegy), az ismétlődő jelzések 15 mp-enként
        private val relayLast = HashMap<String, Long>()
        private val relayLastData = HashMap<String, String>()
        private var pendingLoc: Pair<Any?, List<String>>? = null
        private val flushLoc = Runnable { pendingLoc?.let { (d, t) -> pendingLoc = null; relayNow("loc", d, t) } }

        private fun relaySend(action: String, data: Any?, targets: List<String>) {
            val now = System.currentTimeMillis()
            val gap = when (action) { "loc" -> RELAY_LOC_MS; "watch", "meet", "nav" -> RELAY_REPEAT_MS; else -> 0L }
            val since = now - (relayLast[action] ?: 0L)
            if (action == "loc" && since < gap) {
                val first = pendingLoc == null
                pendingLoc = data to targets
                if (first) main.postDelayed(flushLoc, gap - since)
                return
            }
            if (action != "loc" && since < gap && relayLastData[action] == data.toString()) return
            relayNow(action, data, targets)
        }
        private fun relayNow(action: String, data: Any?, targets: List<String>) {
            if (left) return
            val live = targets.filter { it in relayPeers && !linked(it) }
            if (live.isEmpty()) return
            relayLast[action] = System.currentTimeMillis(); relayLastData[action] = data.toString()
            if (action == "loc") main.removeCallbacks(flushLoc)
            // A relék eseményméret-korlátja miatt a profilkép nem megy át (a fogadó megtartja a korábbit)
            var d = data
            if (action == "hello" && d is JSONObject && d.toString().length > 24_000) { d = JSONObject(d.toString()).apply { remove("avatar"); put("noav", true) }; noAvatar.addAll(live) }
            signaling.publish(JSONObject().put("t", "msg").put("from", selfId).put("to", JSONArray(live)).put("a", action).put("d", d ?: JSONObject.NULL))
        }

        // ───────── Kapcsolatépítés ─────────
        private fun newLink(peerId: String, initiator: Boolean): Link {
            val cfg = PeerConnection.RTCConfiguration(iceServers()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
            lateinit var link: Link
            val gathered = java.util.concurrent.atomic.AtomicBoolean(false)
            val observer = object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED || s == PeerConnection.IceConnectionState.DISCONNECTED)
                        main.post { if (links[peerId] === link) drop(peerId, true) }     // egy régi kapcsolat késői jelzése ne bontsa az újat
                }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
                    if (s == PeerConnection.IceGatheringState.COMPLETE) main.post { sendLocalDescription(link, gathered) }
                }
                override fun onIceCandidate(c: IceCandidate?) {}
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel) { if (!initiator) attach(link, dc) }
                override fun onRenegotiationNeeded() {}
            }
            val pc = factory.createPeerConnection(cfg, observer) ?: throw IllegalStateException("PeerConnection")
            link = Link(peerId, pc)
            links[peerId] = link
            // Biztonsági időkorlát: ha az ICE-gyűjtés nem fejeződik be, a eddigi jelöltekkel küldjük
            main.postDelayed({ sendLocalDescription(link, gathered) }, 5_000)
            return link
        }

        private fun sendLocalDescription(link: Link, once: java.util.concurrent.atomic.AtomicBoolean) {
            if (left || links[link.peerId] !== link || !once.compareAndSet(false, true)) return
            val d = link.pc.localDescription ?: return
            signaling.publish(JSONObject().put("t", if (d.type == SessionDescription.Type.OFFER) "offer" else "answer")
                .put("from", selfId).put("to", link.peerId).put("sdp", d.description))
        }

        private fun attach(link: Link, dc: DataChannel) {
            link.channel = dc
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(p: Long) {}
                override fun onStateChange() {
                    if (dc.state() == DataChannel.State.OPEN) main.post {
                        if (!link.open && links[link.peerId] === link) {
                            link.open = true; link.openedAt = System.currentTimeMillis(); link.rxAt = link.openedAt; unlinkedSince.remove(link.peerId)
                            // Reléről közvetlenre váltott: a társ már „bent” van, nem jelzünk újra érkezést
                            // (kivéve, ha a relén a profilkép nem fért át: az új bemutatkozás most viszi)
                            parked.remove(link.peerId)
                            val fresh = !relayPeers.remove(link.peerId)
                            if (noAvatar.remove(link.peerId) || fresh) listener.onPeerJoin(link.peerId)
                        }
                    } else if (dc.state() == DataChannel.State.CLOSED) main.post { if (links[link.peerId] === link) drop(link.peerId, true) }
                }
                override fun onMessage(b: DataChannel.Buffer) {
                    val bytes = ByteArray(b.data.remaining()).also { b.data.get(it) }
                    val o = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                    if (o.optString("a") == PARK) { brief(3_000); main.post { onPark(link, o.optString("d")) }; return }
                    main.post {
                        link.rxAt = System.currentTimeMillis()
                        runCatching { listener.onMessage(o.getString("a"), o.opt("d"), link.peerId) }
                    }
                }
            })
        }

        // ───────── Jelzések feldolgozása (hi / offer / answer) ─────────
        private fun onSignal(s: JSONObject) {
            if (left) return
            val from = s.optString("from"); if (from.isEmpty() || from == selfId) return
            val now = System.currentTimeMillis()
            seenAt[from] = now
            // Reléken átjött üzenet: a küldő már a tartalék utat használja – mi is (azonnal) így kezeljük
            if (s.optString("t") == "msg") {
                val to = s.optJSONArray("to")
                if (to != null && (0 until to.length()).none { to.optString(it) == selfId }) return
                // Szóró esemény (pl. „elindult”): csak kézbesítjük, kapcsolatot nem építünk miatta
                if (s.optBoolean("b")) { s.optString("a").takeIf { it.isNotEmpty() }?.let { listener.onMessage(it, s.opt("d"), from) }; return }
                // A társ a reléken szól, pedig nálunk „él” a közvetlen kapcsolat, és az régóta néma: nála megszakadt (pl. alvás,
                // hálózatváltás után) – a mi válaszaink is elvesznének benne, ezért bontjuk, és mi is a reléken felelünk
                links[from]?.let { l -> if (l.open && now - l.openedAt > SILENT_LINK_MS && now - l.rxAt > SILENT_LINK_MS) drop(from, false) }
                if (!linked(from) && relayPeers.add(from)) { unlinkedSince[from] = now - RELAY_AFTER_MS; listener.onPeerJoin(from) }
                val a = s.optString("a"); if (a.isEmpty()) return
                listener.onMessage(a, s.opt("d"), from)
                return
            }
            val to = s.optString("to", "")
            if (to.isNotEmpty() && to != selfId) return
            when (s.optString("t")) {
                "hi" -> {
                peerIdle[from] = s.optBoolean("i")
                if (bothIdle(from)) {
                    // Egyikünk sem néz: nem építünk közvetlen kapcsolatot, a társ a relén érhető el
                    if (!linked(from)) {
                        drop(from, false)                       // félbemaradt kapcsolatépítés: már nincs rá szükség
                        if (relayPeers.add(from)) listener.onPeerJoin(from)
                        unlinkedSince[from] = now - RELAY_AFTER_MS
                        // Most lett pihenő: visszajelzünk, hogy ő is annak lásson (különben a ritka jelentkezésünkig eltűnnénk nála)
                        if (parked.add(from)) signaling.publish(hi(selfId))
                    }
                    updateRelay(); return
                }
                // A társ felébredt: jelentkezünk is neki, hogy tudja, elérhetők vagyunk
                if (parked.remove(from) && now - lastHiReply > 3000) { lastHiReply = now; lastOffer.remove(from); signaling.publish(hi(selfId)) }
                if (!linked(from)) {
                    // Gyors ébredés: aki minket néz vagy tőlünk kér, azonnal a reléken kap választ (bemutatkozás + utolsó helyzet),
                    // a közvetlen kapcsolat közben épül; ha az kész, észrevétlenül átvált rá
                    if (wantsMe(s) && relayPeers.add(from)) { unlinkedSince[from] = now - RELAY_AFTER_MS; listener.onPeerJoin(from) }
                }
                if (!links.containsKey(from)) {
                    if (selfId < from) {
                        // Ha a közvetlen kapcsolat már nem sikerült, ritkábban próbáljuk újra (a tartalék út közben megy)
                        val wait = if (from in relayPeers) RELAY_RETRY_P2P_MS else 0L
                        if (now - (lastOffer[from] ?: 0L) >= wait) { lastOffer[from] = now; startOffer(from) }
                    } else if (from !in relayPeers && now - lastHiReply > 3000) {
                        // Mi várjuk az ajánlatot: azonnal jelentkezünk, hogy a másik fél ne a mi (háttérben ritka) „hi”-nkre várjon
                        lastHiReply = now; signaling.publish(hi(selfId))
                    }
                } }
                "offer" -> if (to == selfId) acceptOffer(from, s.optString("sdp"))
                "answer" -> if (to == selfId) links[from]?.pc?.setRemoteDescription(NoopSdp(), SessionDescription(SessionDescription.Type.ANSWER, s.optString("sdp")))
            }
            updateRelay()
        }

        private fun startOffer(peerId: String) {
            runCatching {
                val link = newLink(peerId, true)
                attach(link, link.pc.createDataChannel("pp", DataChannel.Init().apply { ordered = true })!!)
                link.pc.createOffer(object : NoopSdp() {
                    override fun onCreateSuccess(d: SessionDescription) { link.pc.setLocalDescription(NoopSdp(), d) }
                }, MediaConstraints())
            }.onFailure { listener.onError(it.message ?: "offer") }
        }

        private fun acceptOffer(peerId: String, sdp: String) {
            links[peerId]?.let { if (it.open) return; drop(peerId, false) }
            runCatching {
                val link = newLink(peerId, false)
                link.pc.setRemoteDescription(object : NoopSdp() {
                    override fun onSetSuccess() {
                        link.pc.createAnswer(object : NoopSdp() {
                            override fun onCreateSuccess(d: SessionDescription) { link.pc.setLocalDescription(NoopSdp(), d) }
                        }, MediaConstraints())
                    }
                }, SessionDescription(SessionDescription.Type.OFFER, sdp))
            }.onFailure { listener.onError(it.message ?: "answer") }
        }

        // ───────── Bontás, küldés, kilépés ─────────
        private fun drop(peerId: String, notify: Boolean) {
            val l = links.remove(peerId) ?: return
            // A DataChannel natív objektum: a PeerConnection mellett külön is fel kell szabadítani
            runCatching { l.channel?.let { it.unregisterObserver(); it.close() }; l.pc.close(); l.channel?.dispose(); l.pc.dispose() }
            if (l.open) unlinkedSince[peerId] = System.currentTimeMillis()
            if (!notify || !l.open) return
            // Egyeztetett lezárás, vagy mindketten pihenünk: a társ a relén elérhető marad, nem „távozik”
            if (System.currentTimeMillis() - l.parkAt < PARK_GRACE_MS || bothIdle(peerId)) toRelay(peerId) else listener.onPeerLeave(peerId)
        }

        override fun send(action: String, data: Any?, targets: Collection<String>?) {
            val bytes = frame(action, data)
            for (l in links.values) {
                if (!l.open || (targets != null && l.peerId !in targets)) continue
                l.txAt = System.currentTimeMillis()
                runCatching { l.channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) }
            }
            val viaRelay = relayPeers.filter { (targets == null || it in targets) && !linked(it) }
            if (viaRelay.isNotEmpty()) relaySend(action, data, viaRelay)
        }

        override fun broadcastEvent(action: String, data: Any?) {
            main.post { if (!left) signaling.publish(JSONObject().put("t", "msg").put("b", true).put("from", selfId).put("a", action).put("d", data ?: JSONObject.NULL)) }
        }

        override fun suspect(peerId: String) {
            main.post {
                if (left || !linked(peerId)) return@post
                drop(peerId, false)
                // Átmenetileg a reléken át (a közvetlen kapcsolat a szokásos újrapróbálással épül újra)
                relayPeers.add(peerId); unlinkedSince[peerId] = System.currentTimeMillis() - RELAY_AFTER_MS
            }
        }

        override fun disconnect(peerId: String) { main.post { relayPeers.remove(peerId); parked.remove(peerId); seenAt.remove(peerId); drop(peerId, false) } }

        override fun leave() {
            left = true; main.removeCallbacks(announce); main.removeCallbacks(flushLoc); rooms.remove(this)
            signaling.close()
            for (id in links.keys.toList()) drop(id, false)
        }
    }
}

/** Üres SDP-megfigyelő (ahol az eredmény nem kell). */
open class NoopSdp : SdpObserver {
    override fun onCreateSuccess(d: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(e: String?) {}
    override fun onSetFailure(e: String?) {}
}

// ───────── Időzítések ─────────
/** Ennyi ideig marad ébren a CPU egy bejövő jelzés feldolgozására (háttérben). */
const val SIGNAL_AWAKE_MS = 10_000L
/** Teendő nélküli jelzés (kapcsolódó társ rendszeres „hi”-ja): csak a feldolgozásig maradunk ébren. */
const val SIGNAL_QUICK_MS = 1_500L
/** Ennyi ideje csendes relékapcsolatot tekintünk megszakadtnak ébredéskor. */
const val KEEPALIVE_STALE_MS = 5 * 60_000L
/** Ennyi ideig várunk a közvetlen kapcsolatra, mielőtt a tartalék (relés) útra váltunk. */
const val RELAY_AFTER_MS = 20_000L
/** Ennyi ideig él a relés társ az utolsó jele után (háttérben 60 mp-enként jelentkezik). */
const val RELAY_TTL_MS = 150_000L
/** Relén át a helyzet legfeljebb ilyen sűrűn megy. */
const val RELAY_LOC_MS = 3_000L
/** Relén át a változatlan ismétlődő jelzések (nézem, „Találjanak el”, navigáció) legfeljebb ilyen sűrűn. */
const val RELAY_REPEAT_MS = 15_000L
/** Relés társ mellett ilyen időközönként próbáljuk újra a közvetlen kapcsolatot. */
const val RELAY_RETRY_P2P_MS = 120_000L
/** Ennyi csend után zárjuk a közvetlen kapcsolatot, ha egyik fél sem néz (a percenkénti jelentkezéskor nézzük). */
const val PARK_AFTER_MS = 45_000L
/** Az egyeztetés után ennyi ideig számít a zárás megegyezésesnek (nem távozásnak). */
const val PARK_GRACE_MS = 20_000L
/** Pihenő társ ennyi ideig marad elérhetőnek jel nélkül (alvó telefon 4–9 percenként jelentkezik). */
const val PARK_TTL_MS = 45 * 60_000L
/** A lezárás egyeztetésének üzenete a közvetlen csatornán ("ask" / "ok"); a szoba üzenetei közé nem jut. */
private const val PARK = "~park"
