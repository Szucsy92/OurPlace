// ══════════════════════════════════════════════════════════════════════════════
// NostrSignaling.kt — Jelzés Nostr-reléken
//
// Az SDP-csere (és szükség esetén a reléken átmenő titkosított üzenetek) nyilvános Nostr-reléken: titkosított, aláírt
// ephemeral események. Relénként EGY közös kapcsolat él az összes szobára (RelayPool); a szobák csak feliratkozások rajta.
//
// Részei:
//   • RelayPool – relénkénti egyetlen kapcsolat, feliratkozások, újracsatlakozás, elavult kapcsolat frissítése
//   • NostrSignaling – egy szoba jelzése: feliratkozás, esemény aláírása és küldése, lezárás
//   • defaultHttp
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.p2p

import android.os.Handler
import android.os.Looper
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// ───────── RelayPool ─────────
/**
 * Relénként egyetlen WebSocket az összes szobára és a mélyalvás-ellenőrzésre (korábban szobánként és ellenőrzésenként
 * külön 3 kapcsolat nyílt – minden újracsatlakozás és ellenőrzés új TLS-kézfogás volt, és mindegyik külön pingelt).
 * A feliratkozások azonosítóval élnek; a kapcsolat megnyílásakor mind újra kimegy. Az utolsó feliratkozás után
 * fél perccel zárul (a szoba gyors ki-be lépése nem bontja a kapcsolatot).
 */
class RelayPool(private val relays: List<String>, private val http: OkHttpClient,
                /** Megszakadt egy kapcsolat, és hamarosan újrapróbáljuk (alvó CPU mellett ehhez ébren kell maradni). */
                private val onLost: () -> Unit = {}) {
    /** Egy feliratkozás: téma és kezelő. */
    private class Sub(val topic: String, val handler: (JSONObject) -> Unit)
    private val subs = ConcurrentHashMap<String, Sub>()
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    /** Relénkénti kapcsolat-sorszám: a lecserélt (régi) kapcsolat késői visszahívásai így felismerhetők és figyelmen kívül maradnak. */
    private val generation = ConcurrentHashMap<String, Int>()
    private val open = ConcurrentHashMap.newKeySet<String>()
    private val attempts = ConcurrentHashMap<String, Int>()
    /** Utolsó bejövő üzenet relénként (esemény, OK, EOSE, NOTICE): ebből látszik, él-e még a kapcsolat alvás után. */
    private val lastRx = ConcurrentHashMap<String, Long>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    private val idleClose = Runnable { if (subs.isEmpty()) shutdown() }

    /** REQ üzenet egy feliratkozáshoz (az utolsó 30 mp eseményeitől). */
    private fun req(id: String, topic: String) = JSONArray().put("REQ").put(id)
        .put(JSONObject().put("kinds", JSONArray().put(NostrSignaling.KIND)).put("#x", JSONArray().put(topic)).put("since", System.currentTimeMillis() / 1000 - 30)).toString()

    /** Feliratkozás egy témára (szobára); az első feliratkozás nyitja a kapcsolatokat. */
    fun subscribe(topic: String, handler: (JSONObject) -> Unit): String {
        val id = "pp" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        subs[id] = Sub(topic, handler)
        main.removeCallbacks(idleClose)
        synchronized(this) { if (!active) { active = true; relays.forEach { connect(it) } } }
        val r = req(id, topic)
        for (u in open) sockets[u]?.send(r)
        return id
    }

    /** Leiratkozás; az utolsó után 30 mp-cel zárulnak a kapcsolatok. */
    fun unsubscribe(id: String) {
        subs.remove(id) ?: return
        val c = JSONArray().put("CLOSE").put(id).toString()
        for (u in open) sockets[u]?.send(c)
        if (subs.isEmpty()) { main.removeCallbacks(idleClose); main.postDelayed(idleClose, 30_000) }
    }

    /** Üzenet minden nyitott relére. */
    fun send(msg: String) { for (u in open) sockets[u]?.send(msg) }

    /** Alvás után: ami nem nyitott, vagy maxIdleMs óta semmit sem kapott (valószínűleg csendben megszakadt), újracsatlakozik. */
    fun refreshStale(maxIdleMs: Long) {
        if (!active) return
        val now = System.currentTimeMillis()
        for (u in relays) if (u !in open || now - (lastRx[u] ?: 0L) > maxIdleMs) { attempts[u] = 0; connect(u) }
    }

    /** Hányszor maradt néma egymás után a relé a jelentkezésünkre (amelyik sosem igazol vissza, azt nem csatlakoztatjuk örökké újra). */
    private val silent = ConcurrentHashMap<String, Int>()
    /** Az [at]-kor küldött jelentkezésre semmivel sem válaszoló, nyitottnak látszó relék újracsatlakoztatása (legfeljebb kétszer egymás után). */
    fun reconnectSilent(at: Long) {
        if (!active) return
        for (u in open.toList()) {
            if ((lastRx[u] ?: 0L) >= at) { silent[u] = 0; continue }
            if (silent.merge(u, 1) { a, b -> a + b }!! <= 2) { attempts[u] = 0; connect(u) }
        }
    }

    /** Kapcsolódás egy reléhez (a régi kapcsolat lecserélése; nyitáskor minden feliratkozás újra kimegy). */
    private fun connect(url: String) {
        if (!active) return
        val gen = generation.merge(url, 1) { a, b -> a + b }!!
        sockets.remove(url)?.let { old -> runCatching { old.cancel() } }
        open.remove(url)
        val ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            // Egy régi (már lecserélt) kapcsolat késői visszahívása nem írhatja felül az újat
            private fun current() = generation[url] == gen
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!current()) return
                open.add(url); attempts[url] = 0; lastRx[url] = System.currentTimeMillis()
                for ((id, s) in subs) webSocket.send(req(id, s.topic))
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!current()) return
                lastRx[url] = System.currentTimeMillis()
                runCatching {
                    val a = JSONArray(text)
                    if (a.optString(0) != "EVENT") return
                    subs[a.optString(1)]?.handler?.invoke(a.getJSONObject(2))
                }
            }
            // A relé zárni kezdte: visszazárjuk (különben a kapcsolat félig nyitva maradna, és nem lenne újracsatlakozás)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (current()) retry(url) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (current()) retry(url) }
        })
        sockets[url] = ws
    }

    /** Újrapróbálás növekvő várakozással (2 → 4 → … → 30 mp). */
    private fun retry(url: String) {
        open.remove(url)
        if (!active) return
        val n = attempts.merge(url, 1) { a, b -> a + b }!!
        val gen = generation[url]
        if (n <= 2) onLost()                 // csak az első próbákhoz: tartósan net nélkül ne tartsuk ébren a telefont
        main.postDelayed({ if (active && generation[url] == gen && url !in open) connect(url) }, minOf(30_000L, 2000L shl minOf(n - 1, 4)))
    }

    /** Minden kapcsolat lezárása (az utolsó feliratkozás után). */
    private fun shutdown() {
        synchronized(this) { active = false }
        for (u in relays) generation.merge(u, 1) { a, b -> a + b }
        sockets.values.forEach { runCatching { it.close(1000, null) } }
        sockets.clear(); open.clear()
    }
}

// ───────── Egy szoba jelzése ─────────
/**
 * Jelzés (SDP csere) nyilvános Nostr-reléken át: ephemeral (29333) események, a tartalom AES-GCM-mel titkosított.
 * Saját szerver nem kell. A relék listája BuildConfig-ból cserélhető. A kapcsolatokat a közös RelayPool adja.
 */
class NostrSignaling(private val pool: RelayPool, private val crypto: RoomCrypto, private val onSignal: (JSONObject) -> Unit) {
    private val sk = Schnorr.newSecretKey()
    private val pk = Schnorr.publicKey(sk).toHex()
    private val seen = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var subId: String? = null

    /** Bájtok hexadecimálisan. */
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    /** Feliratkozás a szoba témájára; a bejövő eseményt visszafejti, a saját és ismételt eseményeket kiszűri. */
    fun start() {
        if (subId != null) return
        subId = pool.subscribe(crypto.topic) { ev ->
            val id = ev.getString("id")
            if (ev.getString("pubkey") == pk || !seen.add(id)) return@subscribe
            if (seen.size > 2000) seen.clear()
            val plain = crypto.decrypt(ev.getString("content")) ?: return@subscribe
            onSignal(JSONObject(plain))
        }
    }

    // ───────── Esemény küldése és lezárás ─────────
    fun publish(signal: JSONObject) {
        val createdAt = System.currentTimeMillis() / 1000
        val content = crypto.encrypt(signal.toString())
        val tags = JSONArray().put(JSONArray().put("x").put(crypto.topic))
        val serialized = JSONArray().put(0).put(pk).put(createdAt).put(KIND).put(tags).put(content).toString()
        val idBytes = Schnorr.sha256(serialized.toByteArray(Charsets.UTF_8))
        val ev = JSONObject().put("id", idBytes.toHex()).put("pubkey", pk).put("created_at", createdAt).put("kind", KIND)
            .put("tags", tags).put("content", content).put("sig", Schnorr.sign(sk, idBytes).toHex())
        pool.send(JSONArray().put("EVENT").put(ev).toString())
    }

    /** Leiratkozás. */
    fun close() { subId?.let(pool::unsubscribe); subId = null }

    companion object { const val KIND = 29333 }
}

/** Ping 45 mp-enként (korábban 25): a NAT-hozzárendelés így is él, a rádió ritkábban ébred. */
fun defaultHttp(): OkHttpClient = OkHttpClient.Builder().pingInterval(45, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
