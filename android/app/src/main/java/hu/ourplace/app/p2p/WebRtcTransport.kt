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
//   • Takarékos jelentkezés (háttérben ritkuló „hi”), rövid ébrenlét (AwakeLedger): csak addig, amíg a dolog tart
//   • A „hi” tartalma: néz-e (w), kiket (f), kitől kér helyzetet (a) – gyors ébredés csak megosztó telefonnál
//   • Room: bejelentkezés, takarítás, tartalék út a reléken (ritkítva), szóró esemény (pl. „elindult”)
//   • Csendes mód: ha mi nem nézünk senkit és minket sem néznek, a közvetlen kapcsolat nyitva marad, de ritkábban jelez
//   • Kapcsolatépítés (ajánlat, válasz, adatcsatorna), csendben elhalt kapcsolat felismerése relén jelzett kérésnél
//   • send / disconnect / leave
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.p2p

import android.content.Context
import android.os.Handler
import android.os.Looper
import hu.ourplace.app.domain.AwakeLedger
import hu.ourplace.app.domain.AwakeWhy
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
    /** A rövid háttér-ébrenlétek közös nyilvántartása (null: nem tart ébren). */
    private val awake: AwakeLedger? = null,
) : PeerTransport {
    private val main = Handler(Looper.getMainLooper())
    private val http = defaultHttp()
    /** Relénként egy közös kapcsolat minden szobára és az ellenőrzésekre. */
    private val pool = RelayPool(relays, http,
        onLost = { wait -> awake?.relayLost(); if (wait) brief(AwakeWhy.RELAY, RELAY_LOST_AWAKE_MS) },
        onHealthy = { awake?.done(AwakeWhy.RELAY, RELAY_BACK_TAIL_MS) })
    private val factory: PeerConnectionFactory
    private val rooms = ConcurrentHashMap.newKeySet<Room>()

    // ───────── Takarékos jelentkezés és rövid ébrenlét ─────────
    /** Háttérben (senki sem néz, nincs navigáció) a CPU alhat: a jelentkezés ritkul, bejövő jelzésre rövid ideig ébren marad. */
    @Volatile private var relaxed = false
    @Volatile private var looking = false
    @Volatile private var focus: Set<String>? = null
    override fun setLooking(on: Boolean) { looking = on; main.post { rooms.forEach { it.tune() } } }
    /** Csendes mód: háttérben, senki sem néz minket, és mi sem nézünk senkit. */
    private fun quietNow() = relaxed && !looking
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
    /** A „hi” megadott listájában (kiket néz: f, kitől kér: a) szerepel-e ez a telefon. */
    private fun lists(s: JSONObject, key: String): Boolean {
        val me = selfDevice ?: return false
        return s.optJSONArray(key)?.let { a -> (0 until a.length()).any { a.optString(it) == me } } == true
    }
    /** A „hi” küldője épp tőlem kér helyzetet. */
    private fun asksMe(s: JSONObject) = lists(s, "a")
    /** A „hi” engem néz (vagy mindenkit) / tőlem kér helyzetet: azonnal válaszolni kell, nem várva a közvetlen kapcsolatra. */
    private fun wantsMe(s: JSONObject): Boolean {
        if (selfDevice == null) return false
        if (asksMe(s)) return true
        if (!live || !s.optBoolean("w", false)) return false        // nem megosztó telefont a nézés nem ébreszt (nincs mit küldeni)
        return !s.has("f") || lists(s, "f")
    }
    /** Jelentkezés: néz-e most (w), és ha nem mindenkit, kiket (f) – a mélyalvó társ ebből dönti el, felébredjen-e. */
    private fun hi(selfId: String): JSONObject = JSONObject().put("t", "hi").put("from", selfId).put("w", looking)
        .apply { if (looking) focus?.let { put("f", JSONArray(it.toList())) }; if (looking) asks.takeIf { it.isNotEmpty() }?.let { put("a", JSONArray(it.toList())) } }
    override fun setRelaxed(on: Boolean) {
        if (relaxed == on) return
        relaxed = on
        main.post { rooms.forEach { it.tune() } }
        if (!on) main.post { rooms.forEach { it.announceNow(true) } }
    }
    /**
     * Ébresztés után (ébresztő / alvás vége): a megszakadt relékapcsolatok újraépülnek, és minden szoba jelentkezik. A jelentkezést
     * a relé visszaigazolja: amelyiktől 4 mp alatt semmi sem jön, az alvás közben elhalt, és újracsatlakozik. Amint minden relé
     * válaszolt (rendszerint fél másodperc), a telefon visszaalhat – nem várja ki a teljes időkorlátot.
     */
    override fun keepAlive() {
        pool.refreshStale(KEEPALIVE_STALE_MS)
        val at = System.currentTimeMillis()
        main.post { rooms.forEach { it.announceNow(false) } }
        if (rooms.isEmpty()) awake?.done(AwakeWhy.KEEPALIVE, KEEPALIVE_TAIL_MS) else main.postDelayed({ checkAnswers(at) }, ANSWER_POLL_MS)
    }
    /** A jelentkezés visszaigazolásának figyelése: ha minden relé válaszolt, vége az ébrenlétnek; 4 mp után a némák újracsatlakoznak. */
    private fun checkAnswers(at: Long) {
        val (ok, open) = pool.answered(at)
        if (ok == relays.size) { awake?.done(AwakeWhy.KEEPALIVE, KEEPALIVE_TAIL_MS); return }
        if (System.currentTimeMillis() - at < ANSWER_WAIT_MS) { main.postDelayed({ checkAnswers(at) }, ANSWER_POLL_MS); return }
        val again = ok < open && pool.reconnectSilent(at)
        // Két élő relével elérhetők vagyunk: csak az esetleges újracsatlakozást várjuk ki; különben a teljes időkorlátig próbáljuk
        if (ok >= ENOUGH_RELAYS) awake?.done(AwakeWhy.KEEPALIVE, if (again) 2_000L else KEEPALIVE_TAIL_MS)
    }
    /** Bejövő jelzés alvó CPU mellett: a hálózati csomag felébreszti, de a feldolgozáshoz (kapcsolatépítés) ébren kell maradni. */
    private fun brief(why: AwakeWhy, ms: Long) { if (relaxed) awake?.hold(why, ms) }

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

    /**
     * A közvetlen kapcsolat beállításai. [quiet]: ritka életjelek (15 mp a 2,5 helyett, STUN 50 mp a 10 helyett), hogy a rádió pihenhessen;
     * a kapcsolat ettől nyitva marad, kimaradó válasznál a könyvtár magától sűrít. A „néma” határideje (40 mp) mindkét módban azonos:
     * nyitott kapcsolaton nem módosítható, és a gyári 2,5 mp ritka életjeleknél folyamatos sűrítést váltana ki.
     */
    private fun rtcConfig(quiet: Boolean) = PeerConnection.RTCConfiguration(iceServers()).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        iceConnectionReceivingTimeout = LINK_RECEIVING_MS
        if (quiet) { stableWritableConnectionPingIntervalMs = QUIET_PING_MS; stunCandidateKeepaliveIntervalMs = QUIET_STUN_MS }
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
        /** Csendes módban van-e a kapcsolat (ritka életjelek). */
        var quiet = false
    }

    /** Ennyi csend után (és ennyi ideje nyitott kapcsolatnál) gyanús a közvetlen kapcsolat, ha a társ a reléken szól hozzánk. */
    private val SILENT_LINK_MS = 20_000L

    private inner class Room(token: String, val listener: RoomListener) : PeerRoom {
        private val selfId = java.util.UUID.randomUUID().toString().replace("-", "").take(24)
        private val crypto = RoomCrypto(token)
        private val links = ConcurrentHashMap<String, Link>()
        private val signaling = NostrSignaling(pool, crypto) { s ->
            brief(AwakeWhy.SIGNAL, SIGNAL_QUICK_MS)
            main.post { if (needsWork(s)) brief(AwakeWhy.WORK, SIGNAL_AWAKE_MS); onSignal(s); awake?.done(AwakeWhy.SIGNAL, SIGNAL_TAIL_MS) }
        }
        /**
         * Kell-e hosszabban (10 mp) ébren maradni a jelzés miatt: kapcsolatépítés (nekünk szóló ajánlat / válasz), üzenet (pl. kérés,
         * „elindult”), vagy olyan „hi”, amely miatt kapcsolódni / válaszolni kell (még nem kapcsolódó társ, vagy minket néz / tőlünk
         * kér). Akivel a tartalék úton (relén) vagyunk, annak a „hi”-ja csak akkor munka, ha épp esedékes a közvetlen kapcsolat újrapróbálása.
         * Egy már kapcsolódó társ rendszeres (pihenő telefonnál percenkénti) „hi”-jához a feldolgozás ideje elég – különben a
         * két pihenő telefon percenként ébren tartaná egymás processzorát.
         */
        private fun needsWork(s: JSONObject): Boolean {
            val from = s.optString("from"); if (from.isEmpty() || from == selfId) return false
            return when (s.optString("t")) {
                "hi" -> s.optString("to", "").let { it.isEmpty() || it == selfId } && (wantsMe(s) || !linked(from) && (from !in relayPeers || offerDue(from)))
                "offer", "answer" -> s.optString("to", "") == selfId
                "msg" -> s.optJSONArray("to")?.let { to -> (0 until to.length()).any { to.optString(it) == selfId } } ?: true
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
                reap(); updateRelay()
                main.postDelayed(this, nextAnnounceMs())
            }
        }
        /** Előtérben: kapcsolat nélkül 4, kapcsolattal 12 mp. Háttérben: kapcsolattal 60 mp, nélküle fokozatosan ritkulva 60 mp-ig. */
        private fun nextAnnounceMs(): Long {
            val linked = links.values.any { it.open } || relayPeers.isNotEmpty()
            // Néző kapcsolattal: 8 mp (a mélyalvó társ 9 mp-es ellenőrző ablaka biztosan elkapja)
            if (!relaxed) { quiet = 0; return if (linked) (if (looking) 8_000 else 12_000) else 4_000 }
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
        /** A tartalék út be- / kikapcsolása társanként: ha 20 mp alatt nem jött létre közvetlen kapcsolat, a reléken megyünk. */
        private fun updateRelay() {
            val now = System.currentTimeMillis()
            seenAt.entries.removeAll { (id, at) -> now - at > RELAY_TTL_MS && id !in relayPeers }
            for ((id, at) in seenAt.toList()) {
                if (linked(id)) { unlinkedSince.remove(id); relayPeers.remove(id); continue }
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
            if (action == "hello" && d is JSONObject && d.toString().length > 24_000) d = JSONObject(d.toString()).apply { remove("avatar"); put("noav", true) }
            signaling.publish(JSONObject().put("t", "msg").put("from", selfId).put("to", JSONArray(live)).put("a", action).put("d", d ?: JSONObject.NULL))
        }

        // ───────── Csendes mód ─────────
        /** A nyitott kapcsolatok életjeleinek ritmusa a mostani módhoz (ha a könyvtár elutasítja, marad a gyári ritmus). */
        fun tune() {
            val q = quietNow()
            for (l in links.values) if (l.open && l.quiet != q) { l.quiet = q; runCatching { l.pc.setConfiguration(rtcConfig(q)) } }
        }

        // ───────── Kapcsolatépítés ─────────
        private fun newLink(peerId: String, initiator: Boolean): Link {
            val cfg = rtcConfig(false)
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
                            if (!relayPeers.remove(link.peerId)) listener.onPeerJoin(link.peerId)
                            tune()
                        }
                    } else if (dc.state() == DataChannel.State.CLOSED) main.post { if (links[link.peerId] === link) drop(link.peerId, true) }
                }
                override fun onMessage(b: DataChannel.Buffer) {
                    val bytes = ByteArray(b.data.remaining()).also { b.data.get(it) }
                    main.post {
                        link.rxAt = System.currentTimeMillis()
                        runCatching { val o = JSONObject(String(bytes, Charsets.UTF_8)); listener.onMessage(o.getString("a"), o.opt("d"), link.peerId) }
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
                "hi" -> { if (linked(from)) { if (asksMe(s)) verifyLink(from, now) } else {
                    // Gyors ébredés: aki minket néz vagy tőlünk kér, azonnal a reléken kap választ (bemutatkozás + utolsó helyzet),
                    // a közvetlen kapcsolat közben épül; ha az kész, észrevétlenül átvált rá
                    if (wantsMe(s) && relayPeers.add(from)) { unlinkedSince[from] = now - RELAY_AFTER_MS; listener.onPeerJoin(from) }
                }
                if (!links.containsKey(from)) {
                    if (selfId < from) {
                        if (offerDue(from)) { lastOffer[from] = now; startOffer(from) }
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

        /** Mi kezdeményezünk-e, és itt az ideje-e: ha a közvetlen kapcsolat már nem sikerült, ritkábban próbáljuk (a tartalék út közben megy). */
        private fun offerDue(peerId: String) = selfId < peerId &&
            System.currentTimeMillis() - (lastOffer[peerId] ?: 0L) >= (if (peerId in relayPeers) RELAY_RETRY_P2P_MS else 0L)

        /**
         * A társ a relén jelzi, hogy épp tőlünk kér; a kérés a közvetlen kapcsolaton is úton van. Ha ott [LINK_PROBE_MS] alatt semmi sem jön
         * (és eddig is néma volt), a kapcsolat csendben elhalt, amit az alvó telefon magától sokára venne észre: a reléken válaszolunk.
         */
        private fun verifyLink(peerId: String, at: Long) {
            val l = links[peerId] ?: return
            if (at - l.openedAt <= SILENT_LINK_MS || at - l.rxAt <= SILENT_LINK_MS) return
            main.postDelayed({
                if (left || links[peerId] !== l || !l.open || l.rxAt >= at) return@postDelayed
                drop(peerId, false)
                if (relayPeers.add(peerId)) { unlinkedSince[peerId] = System.currentTimeMillis() - RELAY_AFTER_MS; listener.onPeerJoin(peerId) }
            }, LINK_PROBE_MS)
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
            if (notify && l.open) listener.onPeerLeave(peerId)
        }

        override fun send(action: String, data: Any?, targets: Collection<String>?) {
            val bytes = frame(action, data)
            for (l in links.values) {
                if (!l.open || (targets != null && l.peerId !in targets)) continue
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

        override fun disconnect(peerId: String) { main.post { relayPeers.remove(peerId); seenAt.remove(peerId); drop(peerId, false) } }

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
/** Relén jelzett kérésnél ennyit várunk a közvetlen úton érkező kérésre, mielőtt a kapcsolatot elhaltnak vesszük. */
const val LINK_PROBE_MS = 1_500L
/** Csendes módban ilyen időközönként megy életjel a közvetlen kapcsolaton (gyári: 2,5 mp; 30 mp csend után szakadna meg). */
const val QUIET_PING_MS = 15_000
/** Csendes módban a STUN-szerverek felé menő életjelek időköze (gyári: 10 mp). */
const val QUIET_STUN_MS = 50_000
/** Ennyi vétel nélküli idő után számít a kapcsolat gyengének (gyári: 2,5 mp; a csendes ritmusnál hosszabb kell). */
const val LINK_RECEIVING_MS = 40_000
/** Ennyi ideig marad ébren a CPU egy bejövő jelzés feldolgozására (háttérben). */
const val SIGNAL_AWAKE_MS = 10_000L
/** Teendő nélküli jelzés (kapcsolódó társ rendszeres „hi”-ja): legfeljebb ennyi, de a feldolgozás után [SIGNAL_TAIL_MS] múlva vége. */
const val SIGNAL_QUICK_MS = 1_500L
/** A feldolgozott jelzés utáni ráhagyás (az esetleges válasz kimenjen). */
const val SIGNAL_TAIL_MS = 200L
/** Az életben tartás után, ha minden relé válaszolt: ráhagyás. */
const val KEEPALIVE_TAIL_MS = 300L
/** A visszaigazolások figyelésének sűrűsége és határideje életben tartáskor. */
const val ANSWER_POLL_MS = 250L
const val ANSWER_WAIT_MS = 4_000L
/** Az újracsatlakozott relé utáni ráhagyás (a feliratkozás kimenjen, és a közben érkezett jelzés megjöjjön). */
const val RELAY_BACK_TAIL_MS = 1_000L
/** Alvás közben megszakadt relékapcsolat, legfeljebb ennyi ideig marad ébren a CPU, hogy újracsatlakozzon (különben az időzítője is aludna); amint sikerült, vége. */
const val RELAY_LOST_AWAKE_MS = 8_000L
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
