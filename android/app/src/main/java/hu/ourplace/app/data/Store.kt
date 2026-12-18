// ══════════════════════════════════════════════════════════════════════════════
// Store.kt — Helyi tárolás
//
// Minden tartós adat az alkalmazás privát tárolójában (SharedPreferences JSON-ként, útvonalak külön fájlban).
// Nincs fiók, nincs szerver.
//
// Részei:
//   • LocalProfile, Prefs – profil és beállítások adattípusai
//   • Profil, eszközazonosító, Wi-Fi-só
//   • Beállítások, utolsó hely, horgony
//   • Szobák, tagnévsorok, profilképek, személyszínek
//   • Aláírt gazdai műveletek (kizárások)
//   • Navigáció: kedvenc helyek (otthon, munkahely, parkoló, csillag) és úticél-előzmények
//   • Saját helyek (pontok, tanult eltérés, Wi-Fi-minta)
//   • Rögzített útvonalak (fájlonként)
//   • Engedélykérés megtörtént-e
//   • OpenStreetMap-fiók (kliensazonosító, token, felhasználónév)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import android.content.Context
import hu.ourplace.app.domain.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/** Saját profil: név és kép. */
data class LocalProfile(val name: String, val avatar: String?)
/** Beállítások (megosztás, nyomvonalak, navigáció, téma, energia, kijelző…). */
data class Prefs(
    val sharing: Boolean = false, val showTrails: Boolean = false, val trailIds: List<String> = emptyList(),
    val orientation: String = "north", val mapTheme: String = "dark", val addressConsent: String = "ask",
    val hint: Int = 0,                  // súgóbuborékok: következő lépés (>= összes → kész)
    val hintVer: Int = 0,               // a súgó változata, amit utoljára elindítottunk (HINTS_VERSION; bővüléskor újra indul)
    val colorTheme: String = "default", // színtéma (ThemeId.key): dupla koppintás a fejlécben lévő márkanévre
    // Navigáció: hangos bemondás, jármű, fizetős utak kerülése, teherautó adatai
    val navVoice: Boolean = true, val vehicle: String = "car", val avoidTolls: Boolean = false,
    /** Bemondási mód: info / normal (alap) / nav – VoiceMode.key */
    val voiceMode: String = "normal",
    /** Félbehagyott navigáció folytatása újraindításkor (frissítés, bezárás után), kérdés nélkül. */
    val resumeNav: Boolean = true,
    /** Az app a zárképernyő felett is látszik, ha előtérben volt lezáráskor (navigáció közben mindig). */
    val overLock: Boolean = false,
    /** Manőver-bemondásnál a képernyő néhány másodpercre felkapcsol (zárt képernyőnél; navigáció közben). */
    val wakeOnTurn: Boolean = true,
    /** Mélyalvás álló helyzetben (takarékos módban a CPU is alhat; 30% alatt töltés nélkül magától is él). Alapból ki. */
    val deepSleep: Boolean = false,
    val truck: hu.ourplace.app.domain.TruckSpec = hu.ourplace.app.domain.TruckSpec(),
    /** Sebességhatár-túllépés jelzése: "voice" (szöveges, alap) / "beep" (csak hangjelzés) / "off". */
    val speedWarn: String = "voice",
    /** Fejlesztői: traffipax-megadás gombja a térképen (alapból ki; a felvett traffipaxokra kikapcsolva is figyelmeztet). */
    val devCameras: Boolean = false,
    /** Fejlesztői: útvonal-betanítás gombja a térképen (alapból ki; a betanított utakat kikapcsolva is használja a tervező). */
    val devTraining: Boolean = false,
    /** Fejlesztői: a hazai légifotó (2015–16) is a rétegváltó körébe kerül (alapból ki). */
    val devOrtho: Boolean = false,
    /** Forgalmi infó navigációhoz (alapból be): saját TomTom-kulcs (üres: a buildbe tett kulcs), tartaléknak Útinform (NAP) cím, felhasználó, jelszó. */
    /** Műholdas kép a térképen; [maptilerKey]: saját MapTiler-kulcs (üres: a buildbe tett kulcs, annak híján az Esri). */
    val satellite: Boolean = false, val maptilerKey: String = "",
    /** Hazai légifotó (FÖMI/Lechner archív) a műholdkép helyett. */
    val ortho: Boolean = false,
    /** Google-műholdkép (élesebb, frissebb); [googleKey]: saját Google Maps Platform kulcs (üres: a buildbe tett kulcs). */
    val gsat: Boolean = false, val googleKey: String = "",
    val traffic: Boolean = true, val tomtomKey: String = "", val napUrl: String = "", val napUser: String = "", val napPass: String = "",
)

// ───────── Store ─────────
/** Helyi tárolás: az alkalmazás privát SharedPreferences-e (JSON). Nincs fiók, nincs központi tárolás. */
class Store(context: Context) {
    private val sp = context.getSharedPreferences("ourplace", Context.MODE_PRIVATE)
    private val tracksDir = File(context.filesDir, "tracks")
    /** Szöveges érték olvasása. */
    private fun get(k: String) = sp.getString(k, null)
    /** Szöveges érték írása. */
    private fun put(k: String, v: String) = sp.edit().putString(k, v).apply()

    /** A tartózkodások állapota (Visits.kt; újraindítás után folytatódik). Az előző verzió mentett helyes tartózkodását átveszi. */
    fun loadStays(): hu.ourplace.app.domain.StayState? = runCatching {
        val raw = get("stays")
        if (raw == null) {
            // Átvétel a régi formátumból (csak mentett helyen, és ha még ott volt): a középpont a hely első pontja
            val o = org.json.JSONObject(get("placeStay") ?: return null)
            if (o.has("left")) return null
            val pl = loadPlaces().firstOrNull { it.id == o.getString("id") } ?: return null
            val spot = pl.spots.firstOrNull() ?: return null
            val since = o.getLong("since"); val last = o.getLong("in")
            return hu.ourplace.app.domain.StayState(spot.lat, spot.lng, pl.id, pl.name, since, last, last, confirmed = last - since >= hu.ourplace.app.domain.ARRIVE_MS)
        }
        val o = org.json.JSONObject(raw)
        /** Egy tartózkodás kiolvasása. */
        fun visit(v: org.json.JSONObject) = hu.ourplace.app.domain.StayInfo(v.getDouble("lat"), v.getDouble("lng"), v.getLong("since"),
            if (v.has("left")) v.getLong("left") else null, v.optString("name").ifEmpty { null }, v.optBoolean("approx"), v.optBoolean("leftApprox"))
        hu.ourplace.app.domain.StayState(o.getDouble("lat"), o.getDouble("lng"), o.optString("placeId").ifEmpty { null }, o.optString("name").ifEmpty { null },
            o.getLong("since"), o.getLong("near"), o.getLong("obs"), o.optBoolean("confirmed"), o.optBoolean("approx"),
            if (o.has("out")) o.getLong("out") else null, o.optJSONObject("prev")?.let { visit(it) })
    }.getOrNull()
    /** A tartózkodások állapotának mentése. */
    fun saveStays(s: hu.ourplace.app.domain.StayState) = put("stays", org.json.JSONObject()
        .put("lat", s.lat).put("lng", s.lng).put("since", s.since).put("near", s.lastNear).put("obs", s.lastObs)
        .put("confirmed", s.confirmed).put("approx", s.approx).apply {
            s.placeId?.let { put("placeId", it) }; s.name?.let { put("name", it) }; s.outsideSince?.let { put("out", it) }
            s.prev?.let { v -> put("prev", org.json.JSONObject().put("lat", v.lat).put("lng", v.lng).put("since", v.since)
                .put("approx", v.approx).put("leftApprox", v.leftApprox).apply { v.left?.let { put("left", it) }; v.name?.let { put("name", it) } }) }
        }.toString())

    // ───────── Profil, azonosítók ─────────
    fun loadProfile(): LocalProfile? = runCatching {
        val o = JSONObject(get("profile") ?: return null)
        val n = o.optString("name").trim(); if (n.isEmpty()) null else LocalProfile(n, o.optString("avatar").ifEmpty { null })
    }.getOrNull()
    /** Profil mentése. */
    fun saveProfile(p: LocalProfile) = put("profile", JSONObject().put("name", p.name).put("avatar", p.avatar ?: JSONObject.NULL).toString())

    /** Telepítésenkénti állandó só a Wi-Fi-azonosítók hash-eléséhez (saját helyek felismerése); csak ezen a telefonon létezik. */
    fun wifiSalt(): ByteArray {
        get("wifiSalt")?.let { s -> runCatching { java.util.Base64.getDecoder().decode(s) }.getOrNull()?.takeIf { it.size == 16 }?.let { return it } }
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        put("wifiSalt", java.util.Base64.getEncoder().encodeToString(b)); return b
    }

    /** Az eszköz állandó azonosítója (első induláskor generálva). */
    fun deviceId(): String {
        val cur = get("device"); if (cur != null && isDeviceId(cur)) return cur
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }.also { put("device", it) }
    }

    // ───────── Beállítások, utolsó hely, horgony ─────────
    fun loadPrefs(): Prefs = runCatching {
        val o = JSONObject(get("prefs") ?: return Prefs())
        Prefs(o.optBoolean("sharing"), o.optBoolean("showTrails"),
            o.optJSONArray("trailIds")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
            o.optString("orientation", "north"), o.optString("mapTheme", "dark"), o.optString("addressConsent", "ask"), o.optInt("hint", 0), o.optInt("hintVer", 0),
            o.optString("colorTheme", "default"), o.optBoolean("navVoice", true), (if (o.optBoolean("vehDefault")) o.optString("vehicle", "car") else "car"), o.optBoolean("avoidTolls"), o.optString("voiceMode", "normal"), o.optBoolean("resumeNav", true), o.optBoolean("overLock", false), o.optBoolean("wakeOnTurn", true), o.optBoolean("deepSleep", false),
            o.optJSONObject("truck")?.let { t -> val d = hu.ourplace.app.domain.TruckSpec()
                hu.ourplace.app.domain.TruckSpec(t.optDouble("h", d.height), t.optDouble("w", d.width), t.optDouble("l", d.length), t.optDouble("t", d.weight), t.optDouble("a", d.axleLoad), t.optBoolean("hz")) }
                ?: hu.ourplace.app.domain.TruckSpec(),
            speedWarn = o.optString("speedWarn", "voice").takeIf { it == "voice" || it == "beep" || it == "off" } ?: "voice",
            devCameras = o.optBoolean("devCameras"), devTraining = o.optBoolean("devTraining"), devOrtho = o.optBoolean("devOrtho"),
            satellite = o.optBoolean("satellite"), ortho = o.optBoolean("ortho"), gsat = o.optBoolean("gsat"), googleKey = o.optString("googleKey"), maptilerKey = o.optString("maptilerKey"), traffic = o.optBoolean("traffic", true), tomtomKey = o.optString("tomtomKey"), napUrl = o.optString("napUrl"),
            napUser = o.optString("napUser"), napPass = o.optString("napPass"))
    }.getOrDefault(Prefs())
    /** Beállítások mentése. */
    fun savePrefs(p: Prefs) = put("prefs", JSONObject().put("sharing", p.sharing).put("showTrails", p.showTrails)
        .put("trailIds", JSONArray(p.trailIds)).put("orientation", p.orientation).put("mapTheme", p.mapTheme)
        .put("addressConsent", p.addressConsent).put("hint", p.hint).put("hintVer", p.hintVer).put("colorTheme", p.colorTheme)
        .put("navVoice", p.navVoice).put("vehicle", p.vehicle).put("vehDefault", true).put("avoidTolls", p.avoidTolls).put("voiceMode", p.voiceMode).put("resumeNav", p.resumeNav).put("overLock", p.overLock).put("wakeOnTurn", p.wakeOnTurn).put("deepSleep", p.deepSleep).put("speedWarn", p.speedWarn)
        .put("devCameras", p.devCameras).put("devTraining", p.devTraining).put("devOrtho", p.devOrtho)
        .put("satellite", p.satellite).put("ortho", p.ortho).put("gsat", p.gsat).put("googleKey", p.googleKey).put("maptilerKey", p.maptilerKey).put("traffic", p.traffic).put("tomtomKey", p.tomtomKey).put("napUrl", p.napUrl).put("napUser", p.napUser).put("napPass", p.napPass)
        .put("truck", JSONObject().put("h", p.truck.height).put("w", p.truck.width).put("l", p.truck.length).put("t", p.truck.weight).put("a", p.truck.axleLoad).put("hz", p.truck.hazmat))
        .toString())

    // ───────── Betanított útvonalak (csak ezen a telefonon) ─────────
    fun loadTrained(): List<hu.ourplace.app.domain.TrainedRoute> = runCatching { hu.ourplace.app.domain.trainedFromJson(get("trained") ?: return emptyList()) }.getOrDefault(emptyList())
    /** Betanított útvonalak mentése. */
    fun saveTrained(list: List<hu.ourplace.app.domain.TrainedRoute>) = put("trained", hu.ourplace.app.domain.trainedToJson(list))

    /** Az utolsó pontos saját hely (csak ezen a telefonon): induláskor ide áll a kamera, amíg az első pontos fix meg nem jön. */
    fun loadLastPos(): LatLng? = runCatching {
        val o = JSONObject(get("lastPos") ?: return null)
        LatLng(o.getDouble("lat"), o.getDouble("lng"))
    }.getOrNull()
    /** Energia-napló: napok (yyyy-MM-dd) → számlálók; az utolsó 7 nap marad meg. */
    fun loadPowerDays(): Map<String, Map<String, Long>> = runCatching {
        val o = JSONObject(get("powerDays") ?: return emptyMap())
        o.keys().asSequence().associateWith { d -> val m = o.getJSONObject(d); m.keys().asSequence().associateWith { k -> m.getLong(k) } }
    }.getOrDefault(emptyMap())
    /** Egy nap energia-naplójának mentése. */
    fun savePowerDay(day: String, m: Map<String, Long>) {
        val all = loadPowerDays().toMutableMap(); all[day] = m
        val o = JSONObject(); all.keys.sorted().takeLast(7).forEach { d -> o.put(d, JSONObject(all.getValue(d))) }
        put("powerDays", o.toString())
    }
    /** Az utolsó ismert helyzet mentése (induláskor innen indul a térkép). */
    fun saveLastPos(p: LatLng) = put("lastPos", JSONObject().put("lat", p.lat).put("lng", p.lng).toString())

    /** Az utolsó tartósan állva felvett horgony (hely + mentés ideje): újranyitáskor csak friss, egyező mérés mellett használjuk. */
    fun loadAnchor(): Pair<LatLng, Long>? = runCatching {
        val o = JSONObject(get("anchor") ?: return null)
        LatLng(o.getDouble("lat"), o.getDouble("lng")) to o.getLong("at")
    }.getOrNull()
    /** A szűrő horgonyának mentése (újraindítás után nem ugrik). */
    fun saveAnchor(p: LatLng, at: Long) = put("anchor", JSONObject().put("lat", p.lat).put("lng", p.lng).put("at", at).toString())

    // ───────── Szobák, névsorok, profilképek, színek ─────────
    fun loadRooms(): List<SavedRoom> = runCatching {
        val a = JSONArray(get("rooms") ?: return emptyList())
        (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i); val t = o.optString("token")
            if (t.length != ROOM_TOKEN_LENGTH || t.any { it !in ROOM_ALPHABET }) null
            else SavedRoom(t, o.optString("name", "Szoba"), o.optBoolean("owner"), o.optLong("createdAt"),
                o.optString("color").takeIf { isRoomColor(it) } ?: DEFAULT_ROOM_COLOR,
                o.optString("ownerKey").ifEmpty { null }, o.optString("ownerPrivateKey").ifEmpty { null })
        }
    }.getOrDefault(emptyList())
    /** Szobák mentése. */
    fun saveRooms(r: List<SavedRoom>) = put("rooms", JSONArray(r.map {
        JSONObject().put("token", it.token).put("name", it.name).put("owner", it.owner).put("createdAt", it.createdAt)
            .put("color", it.color).put("ownerKey", it.ownerKey ?: JSONObject.NULL).put("ownerPrivateKey", it.ownerPrivateKey ?: JSONObject.NULL)
    }).toString())

    /** Szobák tagnévsorai. */
    fun loadRosters(): Rosters = runCatching {
        val o = JSONObject(get("rosters") ?: return emptyMap())
        o.keys().asSequence().associateWith { k ->
            val a = o.getJSONArray(k)
            (0 until a.length()).mapNotNull { i -> a.getJSONObject(i).let { e ->
                val id = e.optString("deviceId"); if (isDeviceId(id)) RosterEntry(id, e.optString("name"), e.optLong("firstSeen"), e.optLong("lastSeen")) else null } }.takeLast(MAX_ROSTER_PER_ROOM)
        }
    }.getOrDefault(emptyMap())
    /** Tagnévsorok mentése. */
    fun saveRosters(r: Rosters) = put("rosters", JSONObject(r.mapValues { (_, l) -> JSONArray(l.map {
        JSONObject().put("deviceId", it.deviceId).put("name", it.name).put("firstSeen", it.firstSeen).put("lastSeen", it.lastSeen) }) }).toString())

    /** A társak profilképei. */
    fun loadAvatars(): Avatars = runCatching { JSONObject(get("avatars") ?: return emptyMap()).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrDefault(emptyMap())
    /** Profilképek mentése. */
    fun saveAvatars(a: Avatars) = put("avatars", JSONObject(a).toString())

    /** Egyedi személyszínek. */
    fun loadPersonColors(): Map<String, String> = runCatching {
        JSONObject(get("personColors") ?: return emptyMap()).let { o -> o.keys().asSequence().associateWith { o.getString(it) }.filter { isPersonColor(it.value) } }
    }.getOrDefault(emptyMap())
    /** Személyszínek mentése. */
    fun savePersonColors(c: Map<String, String>) = put("personColors", JSONObject(c).toString())
    /** Csillagozott társak (eszközazonosítók): kikapcsolt megosztás mellett is lekérhetik a helyzetünket, amíg néznek. */
    fun loadTrusted(): Set<String> = runCatching { JSONArray(get("trusted") ?: "[]").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
    /** Csillagozottak mentése. */
    fun saveTrusted(t: Set<String>) = put("trusted", JSONArray(t.toList()).toString())
    /** Akik minket csillagoztak (tőlük jött jelzés). */
    fun loadTrustedBy(): Set<String> = runCatching { JSONArray(get("trustedBy") ?: "[]").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
    /** Akik minket csillagoztak – mentés. */
    fun saveTrustedBy(t: Set<String>) = put("trustedBy", JSONArray(t.toList()).toString())

    // ───────── Aláírt gazdai műveletek ─────────
    fun loadControls(): List<RoomControl> = runCatching {
        val a = JSONArray(get("controls") ?: return emptyList()); (0 until a.length()).mapNotNull { parseRoomControl(a.getJSONObject(it), Long.MAX_VALUE / 2) }
    }.getOrDefault(emptyList())
    /** Aláírt gazdai művelet megjegyzése (kizárás, szoba törlése). */
    fun rememberControl(c: RoomControl) {
        val cur = loadControls(); if (cur.any { it.nonce == c.nonce }) return
        put("controls", JSONArray((cur + c).takeLast(500).map { it.toJson() }).toString())
    }

    // ───────── Saját helyek ─────────
    // ───────── Navigáció: kedvenc helyek és előzmények ─────────
    fun loadFavorites(): List<hu.ourplace.app.domain.Favorite> = runCatching {
        val a = JSONArray(get("favs") ?: return emptyList())
        (0 until a.length()).mapNotNull { i -> val o = a.getJSONObject(i)
            hu.ourplace.app.domain.Favorite(o.getString("id"), hu.ourplace.app.domain.FavKind.of(o.optString("kind")), o.optString("name", "Hely"), o.getDouble("lat"), o.getDouble("lng"), o.optLong("at")) }
    }.getOrDefault(emptyList())
    /** Kedvencek mentése. */
    fun saveFavorites(l: List<hu.ourplace.app.domain.Favorite>) = put("favs", JSONArray(l.map {
        JSONObject().put("id", it.id).put("kind", it.kind.key).put("name", it.name).put("lat", it.lat).put("lng", it.lng).put("at", it.at) }).toString())
    /** Úticél-előzmények. */
    fun loadVisits(): List<hu.ourplace.app.domain.Visit> = runCatching {
        val a = JSONArray(get("visits") ?: return emptyList())
        (0 until a.length()).mapNotNull { i -> val o = a.getJSONObject(i)
            hu.ourplace.app.domain.Visit(o.optString("name", "Úticél"), o.getDouble("lat"), o.getDouble("lng"), o.optInt("n", 1), o.optLong("t"), o.optBoolean("off")) }
    }.getOrDefault(emptyList())
    /** Úticél-előzmények mentése. */
    fun saveVisits(l: List<hu.ourplace.app.domain.Visit>) = put("visits", JSONArray(l.map {
        JSONObject().put("name", it.name).put("lat", it.lat).put("lng", it.lng).put("n", it.count).put("t", it.lastAt).put("off", it.offered) }).toString())

    // ───────── Félbehagyott navigáció (újraindításkor folytatható) ─────────
    fun saveNavResume(stops: List<hu.ourplace.app.domain.Waypoint>, vehicle: String) = put("navResume", JSONObject().put("at", System.currentTimeMillis()).put("veh", vehicle)
        .put("stops", JSONArray(stops.map { JSONObject().put("id", it.id).put("name", it.name).put("lat", it.lat).put("lng", it.lng) })).toString())
    /** A folytatható navigáció törlése. */
    fun clearNavResume() = sp.edit().remove("navResume").apply()
    /** A félbehagyott navigáció megállói és járműve; null, ha nincs, vagy 12 óránál régebbi. */
    fun loadNavResume(): Pair<List<hu.ourplace.app.domain.Waypoint>, String>? = runCatching {
        val o = JSONObject(get("navResume") ?: return null)
        if (System.currentTimeMillis() - o.optLong("at") > 12 * 3_600_000L) return null
        val a = o.getJSONArray("stops")
        (0 until a.length()).map { i -> val w = a.getJSONObject(i); hu.ourplace.app.domain.Waypoint(w.getString("id"), w.optString("name", "Úticél"), w.getDouble("lat"), w.getDouble("lng")) }
            .takeIf { it.isNotEmpty() }?.let { it to o.optString("veh", "car") }
    }.getOrNull()

    /** Saját helyek (otthon, munka…, pontjaikkal, Wi-Fi-ujjlenyomattal). */
    fun loadPlaces(): List<Place> = runCatching {
        val a = JSONArray(get("places") ?: return emptyList())
        (0 until a.length()).map { i -> val p = a.getJSONObject(i)
            Place(p.getString("id"), p.optString("name"), p.optString("icon"), p.optString("note"),
                p.optDouble("radius", DEFAULT_RADIUS).coerceIn(MIN_RADIUS, MAX_RADIUS), p.getJSONArray("spots").let { s ->
                    (0 until s.length()).map { j -> val o = s.getJSONObject(j)
                        Spot(o.getString("id"), o.optString("label"), o.getDouble("lat"), o.getDouble("lng"),
                            o.optJSONObject("bias")?.let { Bias(it.getDouble("e"), it.getDouble("n")) },
                            if (o.has("learnedAt") && !o.isNull("learnedAt")) o.getLong("learnedAt") else null, o.optInt("samples"),
                            decodeWifiPrint(o.optString("wifi"))) } }, p.optLong("createdAt")) }.take(50)
    }.getOrDefault(emptyList())
    /** Saját helyek mentése. */
    fun savePlaces(l: List<Place>) = put("places", JSONArray(l.map { p -> JSONObject().put("id", p.id).put("name", p.name).put("icon", p.icon)
        .put("note", p.note).put("radius", p.radius).put("createdAt", p.createdAt).put("spots", JSONArray(p.spots.map { s ->
            JSONObject().put("id", s.id).put("label", s.label).put("lat", s.lat).put("lng", s.lng).put("learnedAt", s.learnedAt ?: JSONObject.NULL)
                .put("samples", s.samples).put("bias", s.bias?.let { JSONObject().put("e", it.e).put("n", it.n) } ?: JSONObject.NULL)
                .put("wifi", encodeWifiPrint(s.wifi)) })) }).toString())

    // ───────── Rögzített útvonalak: egy JSON-fájl útvonalanként (a SharedPreferences ehhez túl nagy lenne) ─────────
    private fun Recording.toJson() = JSONObject().put("id", id).put("personId", personId).put("name", name).put("avatar", avatar ?: JSONObject.NULL)
        .put("color", color).put("startedAt", startedAt).put("endedAt", endedAt ?: JSONObject.NULL).put("distanceM", distanceM).put("saved", saved)
        .put("pts", JSONArray().also { a -> for (p in points) a.put(JSONArray().put(p.lat).put(p.lng).put(p.t)) })

    /** Egy rögzítés beolvasása JSON-ból. */
    private fun parseRecording(o: JSONObject): Recording? {
        val id = o.optString("id"); if (!isDeviceId(id)) return null
        val color = o.optString("color").let { if (it.startsWith("#") && it.length == 7) it else SELF_COLOR }
        val a = o.optJSONArray("pts") ?: return null
        val pts = (0 until minOf(a.length(), REC_MAX_POINTS)).mapNotNull { i ->
            val p = a.optJSONArray(i) ?: return@mapNotNull null
            val lat = p.optDouble(0, Double.NaN); val lng = p.optDouble(1, Double.NaN)
            if (lat.isNaN() || lng.isNaN() || lat !in -90.0..90.0 || lng !in -180.0..180.0) null else TrackPoint(lat, lng, p.optLong(2))
        }
        return Recording(id, o.optString("personId").take(64), o.optString("name").take(40).ifBlank { "Névtelen" },
            o.optString("avatar").takeIf { it.length <= 80_000 && it.startsWith("data:image/") }, color, o.optLong("startedAt"),
            if (o.isNull("endedAt")) null else o.optLong("endedAt"), pts, o.optDouble("distanceM", 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0, o.optBoolean("saved"))
    }

    /** A mentett rögzítések. */
    fun loadRecordings(): List<Recording> = runCatching {
        (tracksDir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).mapNotNull { f ->
            runCatching { parseRecording(JSONObject(f.readText())) }.getOrNull()?.takeIf { it.id + ".json" == f.name }
        }.sortedByDescending { it.startedAt }
    }.getOrDefault(emptyList())

    /** A fájl mérete korlátos: mentéskor a vonalat egyszerűsítjük (a megtett távolság külön mező, ezért nem változik). */
    fun saveRecording(r: Recording) = runCatching {
        tracksDir.mkdirs()
        val out = File(tracksDir, r.id + ".json"); val tmp = File(tracksDir, r.id + ".tmp")
        tmp.writeText(r.copy(points = simplifyTrack(r.points)).toJson().toString())
        if (!tmp.renameTo(out)) { out.delete(); tmp.renameTo(out) }
    }
    /** Rögzítés törlése. */
    fun deleteRecording(id: String) { if (isDeviceId(id)) runCatching { File(tracksDir, "$id.json").delete() } }

    /** A bevezető engedély-kérdezés lezajlott-e (permissionsAsked a webes verzióban). */
    var permissionsAsked: Boolean
        get() = sp.getBoolean("permAsked", false)
        set(v) { sp.edit().putBoolean("permAsked", v).apply() }

    // ───────── OpenStreetMap-fiók (fejlesztői fül) ─────────
    /** Az OSM-en regisztrált OAuth2-alkalmazás azonosítója (nyilvános, nem titok). */
    var osmClientId: String?
        get() = get("osmClientId")
        set(v) { if (v == null) sp.edit().remove("osmClientId").apply() else put("osmClientId", v) }
    /** OSM hozzáférési token (csak ezen a telefonon; kijelentkezéskor törlődik). */
    var osmToken: String?
        get() = get("osmToken")
        set(v) { if (v == null) sp.edit().remove("osmToken").apply() else put("osmToken", v) }
    var osmUser: String?
        get() = get("osmUser")
        set(v) { if (v == null) sp.edit().remove("osmUser").apply() else put("osmUser", v) }
    /** A bejelentkezés közbeni PKCE-ellenőrző (a böngészőből visszatéréskor kell). */
    var osmVerifier: String?
        get() = get("osmVerifier")
        set(v) { if (v == null) sp.edit().remove("osmVerifier").apply() else put("osmVerifier", v) }
}
