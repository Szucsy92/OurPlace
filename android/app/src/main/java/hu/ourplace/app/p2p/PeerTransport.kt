// ══════════════════════════════════════════════════════════════════════════════
// PeerTransport.kt — Átviteli felület
//
// A szoba-szintű, átvitelfüggetlen interfészek (a PeerManager csak ezeket ismeri) és az üzenetkeret.
//
// Részei:
//   • RoomListener
//   • PeerRoom
//   • PeerTransport
//   • frame
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.p2p

import org.json.JSONObject

/** Szoba-szintű, átvitelfüggetlen felület: a PeerManager csak ezt ismeri (WebRTC adatcsatorna alatta). */
interface RoomListener {
    fun onPeerJoin(peerId: String)
    fun onPeerLeave(peerId: String)
    /** action: "hello" | "loc" | "ctrl" | "ask"; data: JSONObject / JSONObject.NULL / Boolean */
    fun onMessage(action: String, data: Any?, peerId: String)
    fun onError(message: String)
}

interface PeerRoom {
    val peers: Set<String>
    fun send(action: String, data: Any?, targets: Collection<String>? = null)
    /** A közvetlen kapcsolat bontása (pl. a gazda által eltávolított tagnál), értesítés nélkül. */
    fun disconnect(peerId: String)
    /** Esemény mindenkinek a reléken át (az alvó, kapcsolat nélküli társ is megkapja); nem épít kapcsolatot. */
    fun broadcastEvent(action: String, data: Any?) {}
    fun leave()
}

interface PeerTransport {
    fun join(token: String, listener: RoomListener): PeerRoom
    /** Könnyű hallgatózás: csak a jelzőcsatornán figyel, jelentkezett-e valaki a szobában (nem épít kapcsolatot). A visszatérő függvény leállítja. */
    /** Mélyalvásból: csak akkor találat, ha valaki NÉZ, és (ha megadta) minket néz (self = saját eszközazonosító). */
    fun peek(token: String, self: String?, onSeen: () -> Unit): () -> Unit = { }
    /** Az app látható (a „hi” ezt viszi: a mélyalvó társ csak erre ébred). */
    fun setLooking(on: Boolean) {}
    /** Kiket nézünk (eszközazonosítók; null: mindenkit). */
    fun setFocus(devices: Set<String>?) {}
    /** Saját eszközazonosító: a „hi”-ban erre néznek / ezt kérik → azonnal a reléken válaszolunk (gyors ébredés). */
    fun setSelf(device: String?) {}
    /** Függő helyzetkérések (eszközazonosítók): a „hi” viszi, így az alvó társ is azonnal megkapja. */
    fun setAsks(devices: Set<String>) {}
    /** Megy-e most a helyzetünk: néző jelentkezésére csak ilyenkor válaszolunk azonnal (a nem megosztó telefon nem ébred). */
    fun setLive(on: Boolean) {}
    /** Háttér (senki sem néz, nincs navigáció): ritkább jelentkezés, a CPU alhat. */
    fun setRelaxed(on: Boolean) {}
    /** Ébresztéskor: elavult kapcsolatok frissítése, jelentkezés. */
    fun keepAlive() {}
}

fun frame(action: String, data: Any?): ByteArray = JSONObject().put("a", action).put("d", data ?: JSONObject.NULL).toString().toByteArray(Charsets.UTF_8)
