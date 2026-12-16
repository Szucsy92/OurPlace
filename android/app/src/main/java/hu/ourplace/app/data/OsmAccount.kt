// ══════════════════════════════════════════════════════════════════════════════
// OsmAccount.kt — OpenStreetMap-fiók és beküldés (hálózat)
//
// Bejelentkezés a saját OSM-fiókkal (OAuth2 + PKCE, kliens-titok nélkül: a böngészőben lépsz be, az OSM a
// ourplace://osm-callback címre küld vissza), és egy új pont beküldése a te nevedben: changeset nyitása, pont
// létrehozása, changeset lezárása. Előtte ellenőrzi, van-e már ilyen nevű hely a közelben (Overpass).
// A token csak ezen a telefonon van; kijelentkezéskor törlődik.
//
// Részei:
//   • OsmState – bejelentkezés állapota a felületnek
//   • login / handleCallback / logout
//   • findDuplicate – azonos nevű hely a közelben
//   • submit – a pont beküldése
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import hu.ourplace.app.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Az OSM-fiók állapota (kliens-azonosító, felhasználó, folyamatban, hiba). */
data class OsmState(val clientId: String? = null, val user: String? = null, val busy: Boolean = false, val error: String? = null)

/** OSM-bejelentkezés (OAuth2 + PKCE, titok nélkül) és pont beküldése. */
class OsmAccount(private val store: Store) {
    companion object {
        const val WEB = "https://www.openstreetmap.org"
        const val API = "https://api.openstreetmap.org/api/0.6"
        const val REDIRECT = "ourplace://osm-callback"
        /** Az OurPlace regisztrált OSM-alkalmazásának azonosítója (nyilvános, nem titok; a kliens-titkot NEM használjuk). */
        const val DEFAULT_CLIENT_ID = "U6LgYMxsXtGS4HVZP8lxdbn3ZcJdC6F5RSe_A1PB3kw"
    }

    /** A használt azonosító: a beállításokban megadott, különben az OurPlace sajátja. */
    private fun clientId() = store.osmClientId ?: DEFAULT_CLIENT_ID
    private val _state = MutableStateFlow(OsmState(clientId(), store.osmUser.takeIf { store.osmToken != null }))
    val state: StateFlow<OsmState> = _state.asStateFlow()
    val token get() = store.osmToken

    /** Saját kliens-azonosító beállítása (üres: a beépített). */
    fun setClientId(id: String) { val v = id.trim().ifEmpty { null }?.takeIf { it != DEFAULT_CLIENT_ID }; store.osmClientId = v; _state.value = _state.value.copy(clientId = clientId(), error = null) }

    // ───────── Bejelentkezés ─────────
    /** Megnyitja az OSM bejelentkezést a böngészőben. */
    fun login(ctx: Context) {
        val id = clientId()
        val verifier = pkceVerifier(); store.osmVerifier = verifier
        val url = "$WEB/oauth2/authorize?response_type=code&client_id=${enc(id)}&redirect_uri=${enc(REDIRECT)}" +
            "&scope=${enc("read_prefs write_api")}&code_challenge=${pkceChallenge(verifier)}&code_challenge_method=S256"
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { _state.value = _state.value.copy(error = "Nem nyitható meg a böngésző.") }
    }

    /** A böngészőből visszatérés (ourplace://osm-callback?code=…): kód → token → felhasználónév. */
    suspend fun handleCallback(uri: Uri) {
        val code = uri.getQueryParameter("code")
        val err = uri.getQueryParameter("error")
        if (code == null) { _state.value = _state.value.copy(error = if (err == "access_denied") "A bejelentkezést elutasítottad." else "Sikertelen bejelentkezés."); return }
        _state.value = _state.value.copy(busy = true, error = null)
        runCatching {
            withContext(Dispatchers.IO) {
                val body = "grant_type=authorization_code&code=${enc(code)}&redirect_uri=${enc(REDIRECT)}&client_id=${enc(clientId())}" +
                    "&code_verifier=${enc(store.osmVerifier ?: "")}"
                val (st, text) = http("POST", "$WEB/oauth2/token", body, "application/x-www-form-urlencoded", null)
                if (st != 200) error("token: HTTP $st")
                val tok = JSONObject(text).getString("access_token")
                val (us, ut) = http("GET", "$API/user/details.json", null, null, tok)
                if (us != 200) error("felhasználó: HTTP $us")
                tok to JSONObject(ut).getJSONObject("user").optString("display_name")
            }
        }.onSuccess { (tok, name) ->
            store.osmToken = tok; store.osmUser = name; store.osmVerifier = null
            _state.value = _state.value.copy(user = name, busy = false)
        }.onFailure { _state.value = _state.value.copy(busy = false, error = "Sikertelen bejelentkezés (${it.message}).") }
    }

    /** Kijelentkezés. */
    fun logout() { store.osmToken = null; store.osmUser = null; _state.value = _state.value.copy(user = null, error = null) }

    // ───────── Ellenőrzés és beküldés ─────────
    /** Van-e már ilyen nevű hely 150 m-en belül (Overpass); a talált név, vagy null. */
    suspend fun findDuplicate(name: String, at: LatLng): String? = withContext(Dispatchers.IO) {
        if (name.isBlank()) return@withContext null
        val words = norm(name).split(" ").filter { it.length >= 4 }.take(3)
        val ql = String.format(java.util.Locale.US, "[out:json][timeout:8];nwr[name](around:150,%.6f,%.6f);out tags 30;", at.lat, at.lng)
        val (st, text) = runCatching { http("POST", OVERPASS.first(), "data=" + enc(ql), "application/x-www-form-urlencoded", null) }.getOrNull() ?: return@withContext null
        if (st != 200) return@withContext null
        val els = JSONObject(text).optJSONArray("elements") ?: return@withContext null
        (0 until els.length()).mapNotNull { els.optJSONObject(it)?.optJSONObject("tags")?.optString("name") }
            .firstOrNull { n -> val h = norm(n); words.isNotEmpty() && words.count { h.contains(it) } >= minOf(2, words.size) }
    }

    /** A pont beküldése a saját fiókkal; a létrejött pont azonosítója. */
    suspend fun submit(d: OsmDraft, appVersion: String): Long = withContext(Dispatchers.IO) {
        val tok = store.osmToken ?: error("Nem vagy bejelentkezve.")
        val tags = osmTags(d)
        val comment = "Új hely: ${d.name.ifBlank { listOf(d.street, d.house).joinToString(" ").trim() }} (helyszíni felmérés)"
        val (cs, ct) = http("PUT", "$API/changeset/create", changesetXml(comment, "OurPlace $appVersion"), "text/xml", tok)
        if (cs == 401) { logout(); error("A bejelentkezés lejárt, lépj be újra.") }
        if (cs != 200) error("changeset: HTTP $cs")
        val changeset = ct.trim().toLong()
        try {
            val (ns, nt) = http("PUT", "$API/node/create", nodeXml(changeset, d.lat, d.lng, tags), "text/xml", tok)
            if (ns != 200) error("pont: HTTP $ns ${nt.take(120)}")
            nt.trim().toLong()
        } finally { runCatching { http("PUT", "$API/changeset/$changeset/close", null, null, tok) } }
    }

    // ───────── HTTP ─────────
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    /** HTTP-kérés az OSM API-hoz (státusz + törzs). */
    private fun http(method: String, url: String, body: String?, type: String?, token: String?): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 8000; c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", USER_AGENT)
        token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        try {
            if (body != null || method == "PUT") {
                c.doOutput = true; type?.let { c.setRequestProperty("Content-Type", "$it; charset=utf-8") }
                c.outputStream.use { it.write((body ?: "").toByteArray()) }
            }
            val st = c.responseCode
            val text = (if (st in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return st to text
        } finally { c.disconnect() }
    }
}
