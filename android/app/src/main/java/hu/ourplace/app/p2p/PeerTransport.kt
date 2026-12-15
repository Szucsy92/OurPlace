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
    fun leave()
}

interface PeerTransport {
    fun join(token: String, listener: RoomListener): PeerRoom
    /** Könnyű hallgatózás: csak a jelzőcsatornán figyel, jelentkezett-e valaki a szobában (nem épít kapcsolatot). A visszatérő függvény leállítja. */
    fun peek(token: String, onSeen: () -> Unit): () -> Unit = { }
    /** Háttér (senki sem néz, nincs navigáció): ritkább jelentkezés, a CPU alhat. */
    fun setRelaxed(on: Boolean) {}
    /** Ébresztéskor: elavult kapcsolatok frissítése, jelentkezés. */
    fun keepAlive() {}
}

fun frame(action: String, data: Any?): ByteArray = JSONObject().put("a", action).put("d", data ?: JSONObject.NULL).toString().toByteArray(Charsets.UTF_8)
