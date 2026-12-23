// ══════════════════════════════════════════════════════════════════════════════
// MapScreen.kt — Fő képernyő
//
// A térképes főképernyő: fejléc, térképablak, személysáv, buborékok, súgó, értesítések, ablakok.
//
// Részei:
//   • ToastMsg / DialogKind / SELF / óra
//   • AppRoot
//   • MapScreen: állapot, mellékhatások, térkép-adatok, elrendezés
//   • Megosztás-kapcsoló (dinamikus kapszula, pulzálással)
//   • Közlekedés-választó
//   • Személykapszula
//   • Kapszula-fény (körbefutó fénycsík lekéréskor / koppintáskor, kijelölő keret)
//   • Térképes pont-kijelölés
//   • Személy-buborék
//   • Súgóbuborékok
//   • Értesítések
//   • Google-kép forrásmegjelölése (összecsukható)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import hu.ourplace.app.BuildConfig
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.data.LocalProfile
import hu.ourplace.app.data.lookupAddress
import hu.ourplace.app.domain.*
import hu.ourplace.app.p2p.RemotePerson
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.Collator
import java.util.Locale

/** Felugró üzenet: fajta, szöveg, leírás, opcionális gomb, megjelenési idő. */
data class ToastMsg(val kind: String, val text: String, val description: String? = null, val action: Pair<String, () -> Unit>? = null, val ms: Long = 4000, val icon: String? = null,
                    /** Csoport: az azonos csoportú új értesítés nem torlódik, hanem a látszó szövegét cseréli (és újraindítja az idejét). */
                    val group: String? = null)

/** Értesítés feltétele: azonos csoportúnál a meglévő helyére (csak a szöveg változik), különben a végére. */
fun androidx.compose.runtime.snapshots.SnapshotStateList<ToastMsg>.post(t: ToastMsg) {
    val i = if (t.group != null) indexOfFirst { it.group == t.group } else -1
    if (i >= 0) set(i, t) else add(t)
}
/** A térkép fölötti dialógusok fajtái. */
enum class DialogKind { WELCOME, PERMISSIONS, VIEWERS, ROOMS, SETTINGS, SHARE, JOIN, TRACKS, JOURNAL }
const val SELF = "self"

/** Másodpercenként frissülő óra (állapotfeliratokhoz). */
@Composable
fun rememberClock(): State<Long> = produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }

/** A felület gyökere: téma, betűk, a térképképernyő. */
@Composable
fun AppRoot(actions: PermissionActions, invite: Invitation?, onInviteDone: () -> Unit, permTick: Int, onExit: () -> Unit) {
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val prefs by g.prefs.collectAsState()
    val fonts = remember { loadFonts(ctx) }
    val palette = remember(prefs.mapTheme, prefs.colorTheme) { paletteFor(ThemeId.of(prefs.colorTheme), prefs.mapTheme == "dark") }
    CompositionLocalProvider(LocalPalette provides palette, LocalFonts provides fonts) {
        MapScreen(actions, invite, onInviteDone, permTick, onExit)
    }
}

/** Sebesség km/h-ban (ismeretlennél „– km/h”). */
private fun kmh(speed: Double?) = if (speed == null || speed.isNaN()) "– km/h" else "${maxOf(0, Math.round(speed * 3.6).toInt())} km/h"
/** A társ kapszulájának alsó sora: nem oszt meg / Találj meg! / navigáció / sebesség. */
private fun personStatus(p: RemotePerson, now: Long): String {
    if (!p.online) return ""
    if (!p.sharing) return "nem oszt meg"
    if (p.meeting) return "Találj meg!"
    p.nav?.let { return "→ ${it.dest.take(14)} · ${clock(it.eta)}" }
    val at = p.at ?: return ""
    if (p.stoppedSince != null) return kmh(0.0)
    if (now - at >= 15000) return kmh(null)
    return kmh(p.speed)
}

/** A fő képernyő: térkép, kapszulák, dialógusok, navigáció, lekérés és követés logikája. */
@Composable
fun MapScreen(actions: PermissionActions, invite: Invitation?, onInviteDone: () -> Unit, permTick: Int, onExit: () -> Unit) {
    // ───────── Állapot ─────────
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val scope = rememberCoroutineScope()
    val self by g.engine.state.collectAsState(); val net by g.peers.state.collectAsState()
    val prefs by g.prefs.collectAsState(); val rooms by g.rooms.collectAsState(); val colors by g.personColors.collectAsState(); val profile by g.profile.collectAsState()
    val clock by rememberClock()
    var dialog by remember { mutableStateOf<DialogKind?>(when { g.profile.value == null -> DialogKind.WELCOME; invite != null -> DialogKind.JOIN; else -> null }) }
    var settingsView by remember { mutableStateOf("main") }
    var shareToken by remember { mutableStateOf<String?>(null) }
    var pendingJoin by remember { mutableStateOf(invite) }
    var follow by remember { mutableStateOf<FollowReq?>(null) }
    // Navigáció közben az érkezésre koppintva: áttekintés + lépéslista, 5 mp érintés nélkül után vissza a saját buborékra
    var showSteps by remember { mutableStateOf(false) }
    // Utolsó érintés a térképen: a saját buborékra visszaugrás ennyi tétlenség után
    var mapTouchAt by remember { mutableLongStateOf(0L) }
    var stepsTick by remember { mutableIntStateOf(0) }
    var focusReq by remember { mutableStateOf<FocusReq?>(null) }
    // Nyitáskor (minden előtérbe lépésnél): 1 = pontos fixre vár, 2 = hozzávetőlegesen odaugrott, a pontosabbra vár, 0 = kész
    var openJump by remember { mutableIntStateOf(1) }
    /** Előtérbe kerülés számlálója (zárképernyő / háttér után): a követett, korábban lekért társ lekérése ilyenkor folytatódik. */
    var resumeTick by remember { mutableIntStateOf(0) }
    /** Akiknek a lekérése ebben a munkamenetben sikerült (megjött a helyzetük): visszatéréskor csak őket kérjük újra (mást nem zavarunk). */
    val pulledOk = remember { mutableSetOf<String>() }
    /** Akinek a helyzetét épp lekérjük (a kapszuláján addig fut a fény, amíg meg nem jön a jelölője). */
    var askFollow by remember { mutableStateOf<String?>(null) }
    /** Kapszula-fény: koppintásonként (és sikeres lekérésnél) egy körbefutás – kapszulánként számláló. */
    val sweeps = remember { mutableStateMapOf<String, Int>() }
    /** Egy körbefutás a kapszulán (koppintás: a folyamat elindult; siker: utána a kijelölés). */
    fun sweep(id: String) { sweeps[id] = (sweeps[id] ?: 0) + 1 }
    /** A saját helyzetünket keressük (a saját kapszulán addig fut a fény, amíg meg nem jön; legfeljebb 30 mp). */
    var selfSearch by remember { mutableStateOf(false) }
    var openAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifeOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifeOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_START) { openJump = 1; openAt = System.currentTimeMillis(); resumeTick++ } }
        lifeOwner.lifecycle.addObserver(obs)
        onDispose { lifeOwner.lifecycle.removeObserver(obs) }
    }
    var exitConfirm by remember { mutableStateOf(false) }
    var addressAskHidden by remember { mutableStateOf(false) }
    // Útvonal-rögzítés és „Találjanak el hozzám”
    val allRecs by g.recorder.all.collectAsState(); val shownIds by g.recorder.shown.collectAsState(); val meeting by g.meeting.collectAsState()
    val recsShown = remember(allRecs, shownIds) { allRecs.filter { it.id in shownIds } }
    val recordingIds = remember(allRecs) { allRecs.filter { it.active }.map { it.personId }.toSet() }
    var menuFor by remember { mutableStateOf<String?>(null) }
    val trustedSet by g.trusted.collectAsState()
    /** Akiknél az automatikus újrakérés leáll (nem csillagozott már / nincs engedélye): csak kézi koppintás kéri újra. */
    val pullStop = remember { mutableSetOf<String>() }
    // A kérésünkre jött válasz: mi történt a társ telefonján
    LaunchedEffect(Unit) {
        g.peers.askReplies.collect { (dev, st) ->
            val n = g.peers.state.value.people[dev]?.name ?: "Ő"
            if (st == "ask" || st == "noperm" || st == "nobg") { pullStop.add(dev); if (askFollow == dev) askFollow = null }   // a kapszula fénye leáll
            when (st) {
                "ask" -> g.toast("info", "$n jóváhagyására vár")
                "noperm" -> g.toast("info", "$n: nincs helyengedély")
                "nobg" -> g.toast("info", "$n: a helyengedély nem „Mindig”")
            }
        }
    }
    var selectReq by remember { mutableStateOf<SelectReq?>(null) }
    var fitReq by remember { mutableStateOf<FitReq?>(null) }
    val recActions = remember { RecActions(
        stop = { id -> g.recorder.stop(id); fitReq = FitReq(id, (fitReq?.n ?: 0) + 1) },
        save = { id -> g.recorder.save(id); g.toast("success", "Útvonal mentve") },
        discard = { id -> g.recorder.discard(id); g.toast("success", "Útvonal törölve") },
        hide = { id -> g.recorder.hide(id) }) }
    val selfTrack by g.engine.track.collectAsState()
    var compassRot by remember { mutableFloatStateOf(0f) }
    val cam = remember { SharedCamera() }
    var window by remember { mutableStateOf<IntArray?>(null) }
    var transportDemo by remember { mutableStateOf(false) }
    /** Súgó: a jelölős lépésnél a saját jelölőn bemutatott hosszú nyomás (színválasztó). */
    var ringDemo by remember { mutableStateOf(false) }
    val toasts = remember { mutableStateListOf<ToastMsg>() }
    var pickTarget by remember { mutableStateOf<Pair<String, String?>?>(null) }
    val centerRef = remember { mutableStateOf<(() -> org.maplibre.android.geometry.LatLng?)?>(null) }
    // Homályos lépéslista-háttér: a térkép pillanatképe elmosva, a panel alakjára vágva
    val snapRef = remember { mutableStateOf<(((android.graphics.Bitmap) -> Unit) -> Unit)?>(null) }
    var stepsBackdrop by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var navPanelRect by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    // A panel még látszik (nyitva vagy éppen csukódik): addig marad a homályos háttér
    var stepsPanelOpen by remember { mutableStateOf(false) }
    val selfColor = colors[SELF_COLOR_KEY] ?: SELF_COLOR
    val addressAllowed = prefs.addressConsent == "yes"
    // Útvonaltervező és navigáció
    val plan by g.navigator.plan.collectAsState(); val navActive by g.navigator.active.collectAsState()
    val navTraffic by g.navigator.navTraffic.collectAsState()
    val training by g.navigator.training.collectAsState(); val returnOffer by g.navigator.returnOffer.collectAsState()
    val detourOffer by g.navigator.detourOffer.collectAsState()
    val speedLimit by g.navigator.speedLimit.collectAsState()
    val routeCams by g.navigator.routeCameras.collectAsState()
    var plannerOpen by remember { mutableStateOf(false) }
    var plannerCompact by remember { mutableStateOf(false) }
    var pickNav by remember { mutableStateOf(false) }
    var navFitN by remember { mutableIntStateOf(0) }
    var navSetHeading by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { g.navigator.cues.collect { c -> toasts.add(ToastMsg("info", c.text, icon = c.icon, ms = 3500)) } }
    // Más appból megosztott hely (Google Maps, Waze, koordináta, geo:) → úticél a tervezőben
    LaunchedEffect(Unit) {
        g.navigator.incoming.collect { txt ->
            g.navigator.incoming.resetReplayCache()
            val hit = hu.ourplace.app.data.placeFromLink(txt, g.engine.state.value.point)
            if (hit == null) {
                // Egy sima webcím, amiben nincs hely (pl. fiók-megerősítés): a böngészőnek adjuk, nem hibaüzenet
                val bare = txt.trim()
                if (Regex("^https?://\\S+$").matches(bare)) openInBrowser(ctx, android.net.Uri.parse(bare))
                else g.toast("warning", "A linkben nincs hely")
                return@collect
            }
            if (g.navigator.active.value == null) g.navigator.openPlanner()      // előbb az alapértelmezett jármű, utána a megálló (különben a régi járművel tervezne)
            g.navigator.addStop(hit.name ?: String.format(Locale.US, "%.5f, %.5f", hit.lat, hit.lng), LatLng(hit.lat, hit.lng))
            if (g.navigator.active.value == null) { dialog = null; plannerOpen = true; plannerCompact = false }
        }
    }
    // A tervező változásakor a kamera a teljes útvonalat mutatja
    LaunchedEffect(plan.routes, plan.selected) { if (plannerOpen && plan.routes.isNotEmpty() && navActive == null) { follow = null; navFitN++ } }
    // A navigáció vége: ha mi kapcsoltuk menetirányra a térképet, visszaállítjuk
    LaunchedEffect(navActive == null) { if (navActive == null && navSetHeading) { navSetHeading = false; g.updatePrefs { it.copy(orientation = "north") } } }

    // ───────── Mellékhatások: meghívó, frissítés, pontos hely, értesítések ─────────
    // Meghívó nyitása közben (új intent) a csatlakozás ablak jelenik meg
    LaunchedEffect(invite) { if (invite != null) { pendingJoin = invite; if (profile != null) dialog = DialogKind.JOIN } }
    LaunchedEffect(permTick) { g.checkForUpdate(false) }
    // Csak „hozzávetőleges” helyengedély: a jelölő több száz métert is tévedhet. Először a rendszer pontosító ablakát kéri, másodszor a beállításokat nyitja (legfeljebb kétszer szól).
    var preciseAsked by remember { mutableStateOf(false) }; var preciseNags by remember { mutableIntStateOf(0) }
    LaunchedEffect(permTick, dialog) {
        if (dialog != null || !Perms.anyLocation(ctx) || Perms.fine(ctx) || preciseNags >= 2) return@LaunchedEffect
        preciseNags++
        toasts.add(ToastMsg("warning", "Hozzávetőleges helyzet", "Kapcsold be a „Pontos hely”-et",
            "Pontosítás" to { if (preciseAsked) Perms.openSettings(ctx) else { preciseAsked = true; actions.requestLocation() } }, 12000))
    }
    LaunchedEffect(Unit) { g.toasts.collect { toasts.add(it) } }
    LaunchedEffect(Unit) { g.shareRequests.collect { dev ->
        val who = g.peers.state.value.people[dev]?.name ?: "Egy szobatársad"
        // Bekapcsolt megosztásnál nincs teendő (már látja): nem szólunk
        if (!g.engine.state.value.sharing) toasts.add(ToastMsg("info", "$who kéri a helyzeted", null, "Megosztás" to { g.engine.setPermissionGranted(Perms.anyLocation(ctx)); g.engine.setSharing(true) }, 15000))
    } }
    val askAddress = dialog == null && prefs.addressConsent == "ask" && !addressAskHidden && profile != null
    LaunchedEffect(askAddress) { if (askAddress) { delay(30000); addressAskHidden = true } }

    // ───────── Térkép-adatok, nyitási ugrás, megosztás-állapot ─────────
    val remote = remember(net.people, colors, net.roster, rooms) {
        val coll = Collator.getInstance(Locale("hu"))
        // A szobák ismert tagjai akkor is látszanak, ha a telefonjuk épp nem érhető el (alszik, vagy az appunk újraindult):
        // a kapszulájukra koppintva a kérés így is elmegy (a jelentkezésünkben utazik, és az alvó telefont felébreszti)
        val offline = rooms.flatMap { r -> net.roster[r.token].orEmpty() }.filter { it.deviceId != g.deviceId && it.deviceId !in net.people }
            .distinctBy { it.deviceId }.map { e -> RemotePerson(e.deviceId, e.name, avatar = net.avatars[e.deviceId], online = false) }
        (net.people.values + offline).map { p -> colors[p.deviceId]?.let { p.copy(color = it) } ?: p }.sortedWith(compareBy<RemotePerson>({ !it.online }).thenComparator { a, b -> coll.compare(a.name, b.name) })
    }
    val mapPeople = remember(profile, selfTrack, remote, self.heading, self.battery, self.speed, selfColor, self.stoppedSince, meeting, self.wifiSnapped, self.still, self.point, self.place, self.stay, self.prevStay) {
        // Ha engem a Wi-Fi a mentett pontra rögzített, a mellettem álló társ jelölője is oda kerül (csak az én képernyőmön)
        val home = self.point?.takeIf { self.wifiSnapped && self.still }
        buildList {
            if (profile != null && selfTrack.isNotEmpty()) add(MapPerson(SELF, profile!!.name, profile!!.avatar, selfColor, selfTrack, true, self.heading, self.battery, self.stoppedSince, self.speed, meeting, place = self.place, stay = self.stay, prevStay = self.prevStay,
                car = self.transport == hu.ourplace.app.domain.TransportMode.CAR))
            for (p in remote) if (p.sharing && p.points.isNotEmpty()) add(MapPerson(p.deviceId, p.name, p.avatar, p.color, p.points.let { pts ->
                val l = pts.last()
                if (home != null && p.online && p.stoppedSince != null && hu.ourplace.app.domain.distanceMeters(LatLng(l.lat, l.lng), home) <= 15.0)
                    pts.dropLast(1) + l.copy(lat = home.lat, lng = home.lng) else pts
            }, false, p.heading, p.battery?.toInt(), p.stoppedSince, p.speed, p.meeting && p.online, 
                p.nav?.takeIf { p.online }?.line ?: emptyList(), p.measurementAt, online = p.online, place = p.place, stay = p.stay, prevStay = p.prevStay,
                car = p.online && p.transport == hu.ourplace.app.domain.TransportMode.CAR))
        }
    }
    /** Van-e helyzete a térképen (megoszt / lekérve, és jött tőle pont). */
    fun hasPosition(id: String) = mapPeople.any { it.id == id }
    val askArrived = askFollow?.let { d -> mapPeople.any { it.id == d } } == true
    LaunchedEffect(askFollow, askArrived) {
        val d = askFollow ?: return@LaunchedEffect
        if (askArrived) { pulledOk.add(d); follow = FollowReq(d, (follow?.request ?: 0) + 1); askFollow = null; sweep(d) }
        else { kotlinx.coroutines.delay(60_000); askFollow = null }
    }
    // Visszatérés (feloldott zárképernyő / háttérből elővett app): ha még mindig őt követjük, és korábban sikerült lekérni,
    // a lekérés magától újra kimegy, és amint megjön a helyzete, a térkép rá áll (nem kell le- és visszakapcsolni a követést)
    // Szabály: amíg egy csillagozott (minket csillagozó) társ ki van jelölve (követjük), és nyitva, bekapcsolt képernyővel nézzük,
    // a lekérés él – ha bármiért leállt (háttér, zárolás, elveszett kapcsolat, a válasz később érkezett), magától újra kimegy
    // (15 mp-enként, amíg meg nem jön a helyzete). Kézi koppintás nem kell. Leáll, ha már nem követjük, vagy ő nem engedi.
    val followId = follow?.id?.takeIf { it != SELF }
    val followP = followId?.let { net.people[it] }
    val needPull = followId != null && followP?.sharing != true && (followId in net.trustedBy || followId in pulledOk) && followId !in pullStop
    // A futó lekérés frissítése (amíg látszik a jelölője) nem indít fényt, és a térképet sem rántja vissza rá
    val followShown by rememberUpdatedState(followId != null && hasPosition(followId))
    LaunchedEffect(followId, needPull, resumeTick) {
        if (!needPull || followId == null) return@LaunchedEffect
        kotlinx.coroutines.delay(800)                       // a „nézem” állapot előbb álljon be (bekapcsolt képernyő)
        while (true) {
            if (g.engine.isVisible && followId !in pullStop) { if (!followShown) askFollow = followId; g.peers.requestShare(followId) }
            kotlinx.coroutines.delay(15_000)
        }
    }
    // A követett társ helyzete (újra) megjött – pl. lekérés után: a kamera azonnal rá áll
    val followedHasPos = follow?.let { it.id != SELF && hasPosition(it.id) } == true
    LaunchedEffect(followedHasPos) { val f = follow; if (followedHasPos && f != null) follow = FollowReq(f.id, f.request + 1) }
    // Újraindítás után folytatott navigáció: a kamera a saját jelölőt követi
    // Áttekintés vége: 5 mp érintés nélkül (vagy bezárásra azonnal) a lista eltűnik, és a kamera visszaugrik a saját buborékra
    LaunchedEffect(stepsTick) {
        if (!showSteps) return@LaunchedEffect
        if (stepsTick >= 0) kotlinx.coroutines.delay(5000)
        showSteps = false
        if (navActive != null && hasPosition(SELF)) follow = FollowReq(SELF, (follow?.request ?: 0) + 1)
    }
    LaunchedEffect(navActive != null) { if (navActive == null) showSteps = false }
    // Kinyitáskor a térkép pillanatképe (a kamera ráúszása után, majd még egyszer, ha közben mozgott) a homályos háttérhez
    LaunchedEffect(showSteps) {
        if (!showSteps) { kotlinx.coroutines.delay(320); if (!showSteps) stepsBackdrop = null; return@LaunchedEffect }
        repeat(2) {
            kotlinx.coroutines.delay(if (it == 0) 250 else 1300)
            snapRef.value?.invoke { b -> stepsBackdrop = b.asImageBitmap() }
        }
    }
    // ALAPSZABÁLY: ha nem követünk senkit (és nem éppen másik személyt), a térkép magától visszatér a saját buborékra –
    // kivéve, amíg térképes kijelölés, nyitott útvonaltervező, lépéslista vagy személy-menü van. Navigáció közben 5 mp,
    // egyébként 8 mp tétlenség (térképérintés) után.
    val camBusy = pickNav || pickTarget != null || showSteps || menuFor != null || (plannerOpen && navActive == null)
    LaunchedEffect(follow == null, camBusy, mapTouchAt, hasPosition(SELF), navActive != null) {
        if (follow != null || camBusy || !hasPosition(SELF)) return@LaunchedEffect
        val idle = if (navActive != null) 5000L else 8000L
        kotlinx.coroutines.delay((idle - (System.currentTimeMillis() - mapTouchAt)).coerceIn(600L, idle))
        if (follow == null) follow = FollowReq(SELF, 1)
    }
    LaunchedEffect(navActive != null, hasPosition(SELF)) { if (navActive != null && follow == null && hasPosition(SELF)) follow = FollowReq(SELF, 1) }
    // Nyitási ugrás: előbb pontosít (acc ≤ 25 m, friss fix), csak utána ugrik rám, vagy a követett személyre. 8 mp után a hozzávetőleges
    // fixre is odaugrik, de a pontosabb fixet még 25 mp-ig megvárja, és arra finomít. Érintésre / kapszulaválasztásra azonnal leáll.
    val selfHas = hasPosition(SELF); val followHas = follow?.let { hasPosition(it.id) } == true
    // Saját helyzet keresése (a saját kapszulára koppintva, ha még nincs): amint megjön, egy kör és kijelölés; 30 mp után a fény leáll
    LaunchedEffect(selfSearch, selfHas) {
        if (!selfSearch) return@LaunchedEffect
        if (selfHas) { selfSearch = false; sweep(SELF); follow = FollowReq(SELF, (follow?.request ?: 0) + 1); return@LaunchedEffect }
        delay(30_000); selfSearch = false
    }
    LaunchedEffect(openJump, clock, self.at, self.acc, selfHas, followHas, follow?.id) {
        if (openJump == 0) return@LaunchedEffect
        val now = System.currentTimeMillis(); val waited = now - openAt
        val f = follow
        if (f != null && f.id != SELF) {
            if (followHas) { follow = FollowReq(f.id, f.request + 1); openJump = 0 } else if (waited > 8000) openJump = 0
            return@LaunchedEffect
        }
        val at = self.at
        if (!selfHas || at == null) { if (waited > 30_000) openJump = 0; return@LaunchedEffect }
        val fresh = now - at < 10_000
        val precise = self.acc?.let { it <= 25.0 } == true
        fun jump() { if (f != null) { follow = FollowReq(SELF, f.request + 1) } else { focusReq = FocusReq(SELF, (focusReq?.n ?: 0) + 1) } }
        when {
            fresh && precise -> { jump(); openJump = 0 }
            // Már egészen máshol vagyunk (a jelölő átugrott oda): a kamera sem várja meg a pontos fixet, vele megy, és a pontosra még finomít
            fresh && openJump == 1 && f == null && (self.acc ?: 999.0) <= 150.0 &&
                self.point?.let { distanceMeters(it, LatLng(cam.lat, cam.lng)) > 300 } == true -> { jump(); openJump = 2 }
            fresh && openJump == 1 && waited > 8000 -> { jump(); openJump = 2 }
            openJump == 2 && waited > 25_000 -> openJump = 0
        }
    }
    val onlineCount = remote.count { it.online }
    val selfFresh = self.at?.let { clock - it < 15000 } ?: false
    val sharingStatus = if (!self.sharing) "off" else if (self.error != null) "lost" else if (!selfFresh) "search" else "live"
    /** Helyzetkérés a társtól (csillagozott társnál engedély nélkül), és ha megjön, a térkép rá áll. */
    fun askToShare(dev: String) {
        val p = net.people[dev]
        askFollow = dev; pullStop.remove(dev)
        // Alvó telefon is megkapja: a kérés 1 percig a jelentkezésünkben utazik, és felébreszti
        val name = p?.name ?: "Ő"
        // Aki csillagozott minket: nem kérünk engedélyt, egyszerűen lekérjük – üzenet helyett a kapszulán körbefutó fény jelzi
        if (g.peers.requestShare(dev)) { if (dev !in net.trustedBy) g.toast("info", "Kérés elküldve: $name") }
        else { askFollow = null; g.toast("info", "Nincs közös szoba") }
    }
    /** Kapszula koppintás: követés be / ki; ha nincs helyzete, lekérés. */
    fun toggleFollow(id: String) {
        openJump = 0   // a felhasználó maga választott: a nyitási ugrás már nem írhatja felül
        sweep(id)      // minden koppintásra egy körbefutás: a folyamat elindult
        // Követjük, de nincs helyzete (a lekérés háttérbe tételkor leállt): a koppintás újra lekér, nem a követést kapcsolja ki
        if (follow?.id == id && (id == SELF || hasPosition(id))) { follow = null; return }
        if (!hasPosition(id)) {
            if (id == SELF) {
                if (self.error == "denied") dialog = DialogKind.PERMISSIONS
                else { g.engine.setPermissionGranted(Perms.anyLocation(ctx)); g.engine.evaluate(); selfSearch = true }   // a fény addig fut, amíg meg nem jön
            } else askToShare(id)   // Koppintás a kapszulán: azonnal lekérjük (csillagozott társnál pár mp múlva látszik, és rá áll a térkép)
            return
        }
        follow = FollowReq(id, (follow?.request ?: 0) + 1)
    }
    /** Megosztás be- / kikapcsolása (engedély-ellenőrzéssel). */
    fun setSharing(v: Boolean) {
        if (v && !Perms.anyLocation(ctx)) { dialog = DialogKind.PERMISSIONS; return }
        g.engine.setPermissionGranted(Perms.anyLocation(ctx)); g.engine.setSharing(v)
        if (v && !Perms.notifications(ctx)) actions.requestNotifications()
    }
    /** „Találjanak el hozzám” kapcsoló. */
    fun toggleMeeting() {
        if (meeting) { g.setMeeting(false); g.toast("info", "Találjanak el hozzám: ki"); return }
        if (!self.sharing && !Perms.anyLocation(ctx)) { dialog = DialogKind.PERMISSIONS; return }
        if (!self.sharing) setSharing(true)
        g.setMeeting(true)
        g.toast("success", "Találjanak el hozzám: be")
    }
    /** Egy személy nyomvonalának rögzítése be / ki. */
    fun toggleRecording(id: String) {
        val act = g.recorder.activeFor(id)
        if (act != null) { g.recorder.stop(act.id); fitReq = FitReq(act.id, (fitReq?.n ?: 0) + 1); return }
        val name: String; val avatar: String?; val color: String
        if (id == SELF) { val pr = profile ?: return; name = pr.name; avatar = pr.avatar; color = selfColor }
        else { val rp = remote.firstOrNull { it.deviceId == id } ?: return; name = rp.name; avatar = rp.avatar; color = rp.color }
        val cur = mapPeople.firstOrNull { it.id == id }?.points?.lastOrNull()
        g.recorder.start(id, name, avatar, color, cur)
        g.toast("success", if (id == SELF) "Rögzítés elindult" else "Rögzítés elindult: $name")
    }
    /** Navigáció indítása a kiválasztott útvonalon. */
    fun startNav() {
        g.navigator.start(); plannerOpen = false
        openJump = 0
        if (prefs.orientation == "north") { navSetHeading = true; g.updatePrefs { it.copy(orientation = "heading") } }
        if (hasPosition(SELF)) follow = FollowReq(SELF, (follow?.request ?: 0) + 1)
    }
    BackHandlerCompat(dialog, exitConfirm, { dialog = null; pendingJoin = null; onInviteDone() }, { exitConfirm = true })
    // a később felvett kezelő az erősebb: nyitott tervezőnél a vissza gomb csak azt zárja
    androidx.activity.compose.BackHandler(enabled = dialog == null && (plannerOpen || pickNav)) { if (pickNav) pickNav = false else plannerOpen = false }

    // ───────── Elrendezés ─────────
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize().background(pal.background)) {
        // Elmosott háttér a térképablakon kívül (veil)
        Box(Modifier.fillMaxSize()) {
            BlurredBackdrop(cam, prefs.mapTheme == "dark", window, Modifier.fillMaxSize().then(if (android.os.Build.VERSION.SDK_INT >= 31) Modifier.blur(10.5.dp) else Modifier))
            Box(Modifier.fillMaxSize().background(pal.veilColor.copy(alpha = .38f)))
            Backdrop()                                   // az AudioPull háttere: három témaszínű fény + finom szemcse
        }

        val land = isLandscapeLayout(); val narrow = isNarrow()
        // Fekvő módban a térkép az állapotsor / navigációs sáv alá ér: a térképen belüli felső és alsó elemek ennyivel beljebb
        val mapInTop = if (land) with(LocalDensity.current) { (WindowInsets.statusBars.getTop(this) - 8.dp.roundToPx()).coerceAtLeast(0).toDp() } else 0.dp
        val mapInBottom = if (land) with(LocalDensity.current) { (WindowInsets.navigationBars.getBottom(this) - 8.dp.roundToPx()).coerceAtLeast(0).toDp() } else 0.dp
        val panelShape = RoundedCornerShape(28.dp)
        val mapPanelBody: @Composable (Modifier) -> Unit = { mod ->
            Box(mod.shadow(10.dp, panelShape, ambientColor = pal.shade.copy(.4f), spotColor = pal.shade.copy(.4f)).clip(panelShape).border(1.dp, pal.glassEdge, panelShape)
                .onGloballyPositioned { c ->
                    val pos = c.positionInRoot(); val root = c.findRootCoordinates().size
                    window = intArrayOf(pos.x.toInt(), pos.y.toInt(), maxOf(0, root.width - pos.x.toInt() - c.size.width), maxOf(0, root.height - pos.y.toInt() - c.size.height))
                }) {
                LiveMap(mapPeople, follow, prefs.showTrails, prefs.trailIds, prefs.orientation, prefs.mapTheme == "dark", cam, { compassRot = it }, addressAllowed,
                    { g.updatePrefs { it.copy(addressConsent = "yes") } }, recsShown, recActions, selectReq, fitReq, Modifier.fillMaxSize(), centerRef,
                    focus = focusReq, onUserTouch = { openJump = 0; mapTouchAt = System.currentTimeMillis() }, snapshotRef = snapRef, ringDemo = ringDemo, satellite = (prefs.satellite || prefs.gsat) && !prefs.ortho, ortho = prefs.ortho, mapTilerKey = prefs.maptilerKey.ifBlank { hu.ourplace.app.BuildConfig.MAPTILER_KEY },
                    google = prefs.gsat && !prefs.ortho, googleKey = prefs.googleKey.ifBlank { hu.ourplace.app.BuildConfig.GOOGLE_KEY },
                    nav = NavMap(plan.routes.takeIf { navActive == null && (plannerOpen || pickNav) } ?: emptyList(), plan.selected, navActive?.route,
                        navActive?.progress?.snap?.seg?.let { it / 5 * 5 } ?: 0, navActive?.legStops ?: if (plannerOpen || pickNav) plan.stops else emptyList(),
                        remote.mapNotNull { p -> p.nav?.takeIf { p.online && p.sharing }?.let { p.color to it } }, navFitN, if (!plannerOpen) 0f else if (plannerCompact) .18f else .5f,
                        navActive?.let { a -> a.progress?.snap?.seg?.let { routeBearing(a.route, it) } }, train = training?.points ?: emptyList(),
                        maneuverZoom = navActive?.let { a -> if (a.arrived) 0.0 else maneuverZoomWeight(a.route, a.progress, self.speed ?: 0.0) } ?: 0.0,
                        cams = if (navActive != null || plannerOpen || pickNav) routeCams else emptyList(),
                        // Forgalmi szakaszok színezése: navigáció közben a friss (az aktív útvonalhoz tartozó), a tervezőben a kiválasztott útvonalé
                        jams = navActive?.let { a -> navTraffic?.takeIf { it.first === a.route }?.second } ?: if (navActive == null && (plannerOpen || pickNav)) plan.traffic ?: emptyList() else emptyList()),
                    onPickRoute = { g.navigator.selectRoute(it) },
                    onNavigateTo = { p ->
                        val last = p.points.lastOrNull()
                        when {
                            g.navigator.active.value != null -> g.toast("info", "Már fut egy navigáció")
                            last == null -> g.toast("warning", "${p.name} helyzete még nem ismert")
                            else -> {
                                // Új terv: egyetlen úticél, a személy mostani helye; a jármű a tervezőben választható, onnan indítható
                                g.navigator.clearPlan(); g.navigator.openPlanner()
                                g.navigator.addStop(p.name, LatLng(last.lat, last.lng))
                                dialog = null; follow = null; plannerOpen = true; plannerCompact = false
                            }
                        }
                    })
                // belső árnyék-gyűrű
                Box(Modifier.fillMaxSize().innerGlow(pal.shade.copy(alpha = .30f)).border(1.dp, pal.tint.copy(alpha = .06f), panelShape))

                // Navigáció: a következő manőver felugró sávja fent; alatta tolódnak a térképgombok
                var bannerH by remember { mutableIntStateOf(0) }
                val btnTop = (if (navActive != null) with(density) { bannerH.toDp() } + 20.dp else 12.dp) + mapInTop
                navActive?.let { a -> NavBanner(a, Modifier.align(Alignment.TopCenter).padding(top = 10.dp + mapInTop, start = 10.dp, end = 10.dp).fillMaxWidth().onGloballyPositioned { bannerH = it.size.height }) }
                // Iránytű
                Box(Modifier.align(Alignment.TopEnd).padding(top = btnTop, end = 12.dp).size(44.dp).glass(shape = CircleShape).indicator(prefs.orientation == "heading").clip(CircleShape)
                    .clickable {
                        val next = if (prefs.orientation == "north") "heading" else "north"
                        g.updatePrefs { it.copy(orientation = next) }
                        if (next == "heading" && follow == null && hasPosition(SELF)) follow = FollowReq(SELF, (follow?.request ?: 0) + 1)
                    }, contentAlignment = Alignment.Center) {
                    Box(Modifier.rotate(compassRot)) {
                        if (prefs.orientation == "heading") LIcon("navigation-2", size = 20.dp, tint = pal.primary) else Txt("N", size = 14f, weight = 700, display = true)
                    }
                }
                // Téma
                Box(Modifier.align(Alignment.TopEnd).padding(top = btnTop + 52.dp, end = 12.dp).size(44.dp).glass(shape = CircleShape).clip(CircleShape)
                    .clickable { g.updatePrefs { it.copy(mapTheme = if (it.mapTheme == "dark") "light" else "dark") } }, contentAlignment = Alignment.Center) {
                    LIcon(if (prefs.mapTheme == "dark") "sun" else "moon", size = 16.dp) }
                // Réteg: térkép → műholdkép (Google; ha nincs kulcs vagy nem ad képet, helyette a MapTiler) → [fejlesztői: hazai légifotó] → térkép
                val imagery = prefs.satellite || prefs.ortho || prefs.gsat
                val hasGoogle = prefs.googleKey.isNotBlank() || hu.ourplace.app.BuildConfig.GOOGLE_KEY.isNotBlank()
                Box(Modifier.align(Alignment.TopEnd).padding(top = btnTop + 104.dp, end = 12.dp).size(44.dp).glass(shape = CircleShape).indicator(imagery).clip(CircleShape)
                    .clickable {
                        // (Google, MapTiler, légifotó) – a műholdkép lépés: Google, ha van kulcs (kiesésekor magától a MapTiler)
                        val (gs, sat, orto) = when {
                            prefs.ortho -> Triple(false, false, false)
                            prefs.satellite || prefs.gsat -> Triple(false, false, prefs.devOrtho)
                            else -> Triple(hasGoogle, !hasGoogle, false)
                        }
                        g.updatePrefs { it.copy(gsat = gs, satellite = sat, ortho = orto) }
                        toasts.post(ToastMsg("info", when { orto -> "Légifotó (2015–16)"; gs || sat -> "Műholdkép"; else -> "Térkép" }, icon = "layers", ms = 2000, group = "layer"))
                    }, contentAlignment = Alignment.Center) {
                    LIcon("layers", size = 17.dp, tint = if (imagery) pal.primary else pal.foreground) }
                // Forrásmegjelölés: Google-képnél „Google · Adatforrások” (koppintásra a teljes lista a térképen), máshol a szolgáltató neve
                if (imagery && prefs.gsat && googleActive.value && !prefs.ortho)
                    GoogleSources(googleAttribution.value.removePrefix("Google · "), Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp + mapInBottom))
                else if (imagery) Txt(if (prefs.ortho) ORTO_ATTRIBUTION else satAttribution.value, Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp + mapInBottom),
                    size = 9f, color = pal.mutedForeground, maxLines = 1)

                // Közlekedés
                key(follow?.id ?: SELF) {
                    val own = follow == null || follow?.id == SELF
                    TransportControl(if (!own) net.people[follow!!.id]?.takeIf { it.online && (it.at ?: 0L) > clock - TRANSPORT_STALE_MS }?.transport else self.transport, own, self.manualTransport != null, transportDemo,
                        Modifier.align(Alignment.BottomStart).padding(bottom = 16.dp + mapInBottom, start = 12.dp)) { mode -> g.engine.setManualTransport(mode) }
                }
                // Sebességhatár: balra lent, a járműválasztó buborék fölött
                if (navActive != null && !stepsPanelOpen) speedLimit?.let { SpeedLimitSign(it, prefs.speedWarn, { m -> g.updatePrefs { p -> p.copy(speedWarn = m) }
                    toasts.post(ToastMsg("info", when (m) { "voice" -> "Túllépés: szöveges jelzés"; "beep" -> "Túllépés: csak hangjelzés"; else -> "Túllépés jelzése kikapcsolva" }, icon = if (m == "off") "volume-x" else "volume-2", ms = 1800, group = "overspeed")) },
                    Modifier.align(Alignment.BottomStart).padding(bottom = 16.dp + 48.dp + 10.dp + mapInBottom, start = 12.dp)) }
                // Útvonaltervező buborék (jobbra lent) / navigáció közben az érkezés és a vezérlők
                if (navActive == null && !pickNav) SearchBubble(plan.stops.isNotEmpty(), { g.navigator.openPlanner(); plannerOpen = true; if (plan.stops.isNotEmpty() && plan.routes.isEmpty()) g.navigator.replan() },
                    Modifier.align(Alignment.BottomEnd).padding(bottom = 16.dp + mapInBottom, end = 12.dp))
                // Útvonal betanítása / traffipax megadása (fejlesztői kapcsolókkal, alapból rejtve): jobbra lent, az útvonaltervező
                // buborék / a navigációs sáv (érkezés, hátralévő km) fölött. A futó betanítás kikapcsolt kapcsolónál is leállítható.
                if (!plannerOpen && !pickNav) {
                    val barH = if (navActive != null) maxOf(56.dp, with(density) { navPanelRect.height.toDp() }) + 12.dp else 48.dp + 16.dp
                    val showTrain = prefs.devTraining || training != null
                    if (showTrain) TrainButton(training != null, { g.navigator.toggleTraining() }, Modifier.align(Alignment.BottomEnd).padding(bottom = barH + 8.dp + mapInBottom, end = 12.dp))
                    if (prefs.devCameras) CameraButton({ g.navigator.teachCamera() },
                        Modifier.align(Alignment.BottomEnd).padding(bottom = barH + 8.dp + (if (showTrain) 48.dp + 8.dp else 0.dp) + mapInBottom, end = 12.dp))
                }
                // Letérés után: „Vissza az autópályára?” – csak ha az gyorsabb (a betanítás gomb fölött)
                if (navActive != null) returnOffer?.let { o ->
                    val barH = maxOf(56.dp, with(density) { navPanelRect.height.toDp() }) + 12.dp
                    ReturnOfferCard(o, { g.navigator.acceptReturn() }, { g.navigator.declineReturn() },
                        Modifier.align(Alignment.BottomStart).padding(bottom = barH + 8.dp + 48.dp + 8.dp + 56.dp + mapInBottom, start = 12.dp, end = 12.dp).fillMaxWidth())
                }
                // Forgalmi esemény: „Kerülő úton folytatod?” – Igen: kerülőre vált, Nem: marad (válasz nélkül 1 perc után eltűnik)
                if (navActive != null) detourOffer?.let { o ->
                    val barH = maxOf(56.dp, with(density) { navPanelRect.height.toDp() }) + 12.dp
                    DetourOfferCard(o, { g.navigator.acceptDetour() }, { g.navigator.declineDetour() },
                        Modifier.align(Alignment.BottomStart).padding(bottom = barH + 8.dp + 48.dp + 8.dp + 56.dp + mapInBottom, start = 12.dp, end = 12.dp).fillMaxWidth())
                }
                // Kinyitott lépéslista: bárhova koppintva a térképen becsukódik
                if (showSteps && navActive != null) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { stepsTick = -Math.abs(stepsTick) - 1 } })
                navActive?.let { a -> NavBar(a, prefs.navVoice, { g.updatePrefs { it.copy(navVoice = !it.navVoice) } },
                    VoiceMode.of(prefs.voiceMode), { val m = VoiceMode.of(prefs.voiceMode).next(); g.updatePrefs { it.copy(voiceMode = m.key) }
                        toasts.post(ToastMsg("info", "Bemondás: ${m.label}", icon = "volume-2", ms = 1800, group = "voice")) },
                    onOverview = { follow = null; navFitN++; showSteps = true; stepsTick = Math.abs(stepsTick) + 1 }, onStop = { showSteps = false; g.navigator.stop() },
                    modifier = Modifier.align(Alignment.BottomStart).padding(bottom = 12.dp + mapInBottom, start = if (stepsPanelOpen) 12.dp else 68.dp, end = 12.dp).fillMaxWidth()
                        .onGloballyPositioned { navPanelRect = it.boundsInParent() },
                    expanded = showSteps, onStepsTouch = { stepsTick = Math.abs(stepsTick) + 1 },
                    onCollapse = { stepsTick = -Math.abs(stepsTick) - 1 }, onOpenChange = { stepsPanelOpen = it },
                    backdrop = stepsBackdrop, backdropOffset = navPanelRect.topLeft, frosted = stepsBackdrop != null && android.os.Build.VERSION.SDK_INT >= 31,
                    stepsMaxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.5f).dp - 140.dp) }
                // Lépéslista (az érkezési idő fölött); görgetéskor az 5 mp-es visszaugrás újraindul
                // Cím-kérdés
                if (askAddress && navActive == null) Row(Modifier.align(Alignment.BottomStart).padding(bottom = 16.dp, start = 72.dp, end = 64.dp).fillMaxWidth().heightIn(min = 48.dp).glass(shape = CircleShape).padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                    Txt("Cím megjelenítése?", Modifier.weight(1f), size = 12f, weight = 600, lineHeight = 15f)
                    PPButton({ g.updatePrefs { it.copy(addressConsent = "no") } }, variant = Variant.Ghost, small = true) { BtnText("Nem", it, true) }
                    PPButton({ g.updatePrefs { it.copy(addressConsent = "yes") } }, Modifier.indicator(true), variant = Variant.Ghost, small = true) { BtnText("Igen", pal.primary, true) }
                }
                // Mérés: jelölés egy koppintással (a célkereszt alatt nem látszik)
                if (pickTarget == null && navActive == null && !pickNav) MeasureBar(Modifier.align(Alignment.TopStart).padding(top = 12.dp, start = 12.dp, end = 64.dp).fillMaxWidth())
                // Térképes kijelölés: úticél a tervezőhöz
                if (pickNav) PickOverlay({ pickNav = false; plannerOpen = true }, "Állítsd a célkeresztet az úticélra") {
                    centerRef.value?.invoke()?.let { c -> g.navigator.addStop("Pont a térképen", LatLng(c.latitude, c.longitude)) }
                    pickNav = false; plannerOpen = true
                }
                // Térképes kijelölés (saját helyek)
                pickTarget?.let { t -> PickOverlay({ pickTarget = null; dialog = DialogKind.SETTINGS; settingsView = "places" }) {
                    val c = centerRef.value?.invoke()
                    if (c != null) {
                        val places = g.places.value
                        g.savePlaces(places.map { p -> if (p.id != t.first) p else if (t.second == null) p.copy(spots = p.spots + newSpot(LatLng(c.latitude, c.longitude), "Pont ${p.spots.size + 1}"))
                            else p.copy(spots = p.spots.map { s -> if (s.id == t.second) s.copy(lat = c.latitude, lng = c.longitude, bias = null, learnedAt = null, samples = 0) else s }) })
                    } else g.toast("warning", "A térkép még nem kész")
                    pickTarget = null; dialog = DialogKind.SETTINGS; settingsView = "places"
                } }
            }
        }
        // A térképpanel mozgatható tartalom: állóról fekvőre váltva a LiveMap (és a MapView) nem épül újra, csak átkerül az új helyére,
        // így forgatáskor nem tölti újra a térképet, csak elfordul a kép. A tartalom mindig a legfrissebb lambdát futtatja.
        val mapPanelState = rememberUpdatedState(mapPanelBody)
        val mapPanel = remember { movableContentOf<Modifier> { mod -> val body = mapPanelState.value; body(mod) } }
        // Az emberek listája: ugyanaz a tartalom a vízszintes (álló) és a függőleges (fekvő) sávban
        val railContent: LazyListScope.() -> Unit = {
            if (profile != null) item { PersonCapsule("Én", profile!!.avatar, profile!!.name, selfColor, follow?.id == SELF,
                if (selfFresh) "on" else if (self.error != null) "warn" else "wait", if (meeting) "Találj meg!" else if (self.at != null) kmh(self.speed) else "",
                recording = SELF in recordingIds, loading = selfSearch, sweep = sweeps[SELF] ?: 0, onLongPress = { menuFor = SELF }) { toggleFollow(SELF) } }
            items(remote, key = { it.deviceId }) { p ->
                PersonCapsule(p.name, p.avatar, p.name, p.color, follow?.id == p.deviceId,
                    if (!p.online) "warn" else if (!p.sharing) "off" else if (p.at != null && clock - p.at < 15000) "on" else "wait", if (!p.sharing && p.online && p.deviceId in net.trustedBy) "lekérhető" else personStatus(p, clock), recording = p.deviceId in recordingIds,
                    loading = askFollow == p.deviceId && !hasPosition(p.deviceId), sweep = sweeps[p.deviceId] ?: 0, onLongPress = { menuFor = p.deviceId }) { toggleFollow(p.deviceId) }
            }
            if (remote.isEmpty()) item { PersonCapsule("Meghívó", null, "+", "", false, "none", "Szoba", invite = true, sweep = sweeps["invite"] ?: 0) { sweep("invite"); dialog = DialogKind.ROOMS } }
        }
        val onSettings = { settingsView = "main"; dialog = DialogKind.SETTINGS }
        val insBottom = with(density) { WindowInsets.safeDrawing.getBottom(this).toDp() }

        // Margók: oldalt a biztonságos terület + 9 dp, fent az állapotsor + 4 dp, a sorok között 10 dp
        // Fent csak az állapotsor (és a kamera-kivágás) alá kerül a fejléc, a gesztussáv-ráhagyás nélkül: így a térkép is nagyobb
        if (!land) Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
            .windowInsetsPadding(SafeInsets.only(WindowInsetsSides.Horizontal)).padding(top = 4.dp, start = 9.dp, end = 9.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // ── Fejléc: márkanév, jobbra a megosztás kapszulája és a beállítások (a szobák a Beállításokban) ──
            // A márkanév mindig teljes méretű: a kapszula csak a köztük maradt helyen nyílik ki (a felirata ott rövidül,
            // ha kell), így nem tolja össze a nevet és a jelet.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Márkanév: dupla koppintás = következő színtéma
                Brand()
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    SharingControl(sharingStatus, narrow = narrow) { setSharing(!self.sharing) }
                }
                HeaderButton("settings-2", dialog == DialogKind.SETTINGS, onlineCount, narrow, onSettings)
            }
            mapPanel(Modifier.weight(1f).fillMaxWidth())
            // ── Személysáv (vízszintes) ──
            Box(Modifier.fillMaxWidth().layout { m, c -> val p = m.measure(c.copy(maxWidth = c.maxWidth + 18.dp.roundToPx())); layout(c.maxWidth, p.height) { p.place(-9.dp.roundToPx(), 0) } }) {
                val fade = Brush.horizontalGradient(0f to Color.Transparent, 0.05f to Color.Black, 0.95f to Color.Black, 1f to Color.Transparent)
                LazyRow(Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent { drawContent(); drawRect(fade, blendMode = BlendMode.DstIn) },
                    contentPadding = PaddingValues(start = 21.dp, end = 21.dp, top = 10.dp, bottom = maxOf(15.2.dp, insBottom + 8.dp)),
                    horizontalArrangement = Arrangement.spacedBy(9.6.dp), content = railContent)
            }
        } else Row(Modifier.fillMaxSize().windowInsetsPadding(SafeInsets.only(WindowInsetsSides.Horizontal)).padding(horizontal = 9.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // ── Fekvő mód: bal oldalt a térkép (felül-alul szinte a kijelző széléig, mint álló módban oldalt),
            //    jobb oldalt egy kapszula széles kezelősáv (az az állapotsor / navigációs sáv alatt marad) ──
            mapPanel(Modifier.weight(1f).fillMaxHeight())
            // Alul csak a navigációs sáv magassága (mint a térképnél) mínusz a 14 dp-s halványítási sáv, nem a teljes kézmozdulat-sáv: így a kapszulák sávja lejjebb ér
            val railBottom = with(LocalDensity.current) { (WindowInsets.navigationBars.getBottom(this) - 8.dp.roundToPx()).coerceAtLeast(0).toDp() }
            Column(Modifier.width(176.dp).fillMaxHeight().windowInsetsPadding(SafeInsets.only(WindowInsetsSides.Top)).padding(bottom = (railBottom - 14.dp).coerceAtLeast(0.dp)), verticalArrangement = Arrangement.SpaceBetween) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 4.dp)) { Brand() }
                    SharingControl(sharingStatus, landscape = true) { setSharing(!self.sharing) }
                    HeaderButton("settings-2", dialog == DialogKind.SETTINGS, onlineCount, false, onSettings, landscape = true, modifier = Modifier.fillMaxWidth())
                }
                LandscapeRail(railContent)
            }
        }

        // ── Súgóbuborékok ── (bővült tartalomnál egyszer újra elindul)
        LaunchedEffect(prefs.hintVer) {
            if (prefs.hintVer < HINTS_VERSION) g.updatePrefs {
                // 2 → 3: bekerült a rétegváltó (5. lépés). Aki végignézte, annak kész marad (a Súgóból újraindítható);
                // aki félúton jár, ugyanott folytatja. Régebbi változatról: elölről.
                val h = when { it.hintVer == 2 && it.hint >= HINTS.size - 1 -> HINTS.size; it.hintVer == 2 && it.hint >= 4 -> it.hint + 1; it.hintVer == 2 -> it.hint; else -> 0 }
                it.copy(hint = h, hintVer = HINTS_VERSION)
            }
        }
        if (profile != null && dialog == null && prefs.hint < HINTS.size) HintBubbles(prefs.hint, { g.updatePrefs { it.copy(hint = prefs.hint + 1) } }, { g.updatePrefs { it.copy(hint = HINTS.size) } }, { transportDemo = it }, { ringDemo = it })

        // ── Útvonaltervező: a billentyűzettel együtt felemelkedő lap ──
        AnimatedVisibility(plannerOpen && !pickNav && navActive == null, Modifier.fillMaxSize(),
            enter = slideInVertically(tween(260)) { it / 3 } + fadeIn(tween(200)), exit = slideOutVertically(tween(200)) { it / 3 } + fadeOut(tween(160))) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(SafeInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).imePadding().navigationBarsPadding()
                .padding(start = 9.dp, end = 9.dp, bottom = 9.dp, top = 64.dp), contentAlignment = Alignment.BottomCenter) {
                RoutePlannerSheet(remote.filter { it.online && it.sharing && it.points.isNotEmpty() }.map { PersonTarget(it.name, it.color, LatLng(it.points.last().lat, it.points.last().lng)) },
                    compact = plannerCompact, onCompact = { c -> plannerCompact = c; if (plan.routes.isNotEmpty()) { follow = null; navFitN++ } },
                    onClose = { plannerOpen = false; plannerCompact = false }, onPickOnMap = { pickNav = true }, onStart = { startNav() }, modifier = Modifier.widthIn(max = 560.dp))
            }
        }

        // ── Értesítések: felugró sávok fent ──
        ToastHost(toasts)

        // ── Hosszú nyomás a kapszulán: rögzítés, „találjanak el hozzám”, út hozzá, mentett útvonalak, (saját) napló ──
        menuFor?.let { id ->
            val mp = if (id == SELF) null else remote.firstOrNull { it.deviceId == id }
            val pr = profile
            if ((id == SELF && pr != null) || mp != null) {
                Box(Modifier.fillMaxSize().background(pal.dialogBackdrop))
                CapsuleMenu(name = if (id == SELF) pr!!.name else mp!!.name, avatar = if (id == SELF) pr!!.avatar else mp!!.avatar, color = if (id == SELF) selfColor else mp!!.color,
                    isSelf = id == SELF, recording = id in recordingIds, meeting = meeting, personMeeting = mp?.let { it.meeting && it.online && it.sharing } == true,
                    onRecord = { menuFor = null; toggleRecording(id) }, onMeeting = { menuFor = null; toggleMeeting() },
                    onRouteToHim = { menuFor = null; follow = null; selectReq = SelectReq(id, (selectReq?.n ?: 0) + 1) },
                    onSaved = { menuFor = null; dialog = DialogKind.TRACKS }, onDismiss = { menuFor = null },
                    onJournal = if (id == SELF) ({ menuFor = null; dialog = DialogKind.JOURNAL }) else null,
                    trusted = id in trustedSet, onTrust = if (id == SELF) null else ({
                        val on = id !in trustedSet; g.setTrusted(id, on); menuFor = null
                        g.toast("success", if (on) "${mp?.name ?: "Ő"} lekérheti a helyzeted" else "${mp?.name ?: "Ő"} már nem kérheti le")
                    }),
                    onAsk = if (id == SELF || mp?.sharing == true) null else ({ menuFor = null; sweep(id); askToShare(id) }))
            }
        }

        // ── Ablakok ──
        DialogHost(dialog, settingsView, { settingsView = it }, shareToken, { shareToken = it }, pendingJoin, { pendingJoin = it }, exitConfirm, { exitConfirm = it }, actions, permTick,
            onDialog = { dialog = it }, onPick = { t -> pickTarget = t; dialog = null }, onResetHints = { g.updatePrefs { it.copy(hint = 0) }; dialog = null }, onInviteDone = onInviteDone, onExit = onExit, selfColor = selfColor,
            selfTrackClear = { g.engine.clearTrack() },
            onShowTrack = { id -> g.recorder.show(id); fitReq = FitReq(id, (fitReq?.n ?: 0) + 1); dialog = null })
    }
}

/** Vissza gomb: nyitott dialógus bezárása, különben kilépés megerősítése. */
@Composable
private fun BackHandlerCompat(dialog: DialogKind?, exitConfirm: Boolean, closeDialog: () -> Unit, askExit: () -> Unit) {
    androidx.activity.compose.BackHandler(enabled = dialog == null) { askExit() }
}

// ───────── Megosztás-kapcsoló (SharingControl) ─────────
/**
 * Dinamikus megosztás-kapszula a fejlécben. Állapotváltáskor kinyílik (ikon + felirat), ~2,8 mp múlva rugósan
 * visszahúzódik ikonná; fekvő módban mindig nyitva. Bekapcsolt megosztásnál a kapszula alakját követő gyűrű pulzál
 * a téma jelzőszínében (keresés: sárga, gyorsabb; nincs jel: piros, lassú), kikapcsolva nincs pulzálás.
 */
@Composable
fun SharingControl(status: String, narrow: Boolean = false, landscape: Boolean = false, onToggle: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(status) { expanded = true; delay(2800); expanded = false }
    val open = expanded || landscape
    val on = status != "off"
    // Rövid feliratok: álló módban a márkanév és a beállítások gomb között is elférnek
    val label = when (status) { "off" -> "Leállítva"; "live" -> "Megosztva"; "search" -> "Keresés…"; "lost" -> "Nincs jel"; else -> "" }
    val target = when (status) { "live" -> pal.signal; "search" -> pal.warn; "lost" -> pal.destructive; else -> pal.mutedForeground }
    val color by animateColorAsState(target, tween(400), label = "scc")
    val bg by animateColorAsState(if (on) lerp(pal.glassBg, target, .18f) else pal.glassBg, tween(400), label = "scb")
    val edge by animateColorAsState(if (on) target.copy(alpha = .45f) else pal.glassEdge, tween(400), label = "sce")
    // Pulzálás: a gyűrű a kapszula szélétől 7 dp-ig tágul és elhalványul; az ütem az állapottól függ
    val period = when (status) { "search" -> 1200; "lost" -> 2600; else -> 2000 }
    val t = rememberInfiniteTransition(label = "sig")
    val k by t.animateFloat(0f, 1f, infiniteRepeatable(tween(period, easing = LinearEasing)), label = "k")
    val h = 44.dp
    Row(Modifier.then(if (landscape) Modifier.fillMaxWidth() else Modifier).height(h)
        .drawBehind {
            if (!on) return@drawBehind
            val e = FastOutSlowInEasing.transform((k / .8f).coerceAtMost(1f))
            val spread = 7.dp.toPx() * e
            val a = .5f * (1f - e)
            if (a > .01f) drawRoundRect(color.copy(alpha = a), Offset(-spread, -spread), Size(size.width + 2 * spread, size.height + 2 * spread),
                CornerRadius(size.height / 2 + spread), style = Stroke(2.dp.toPx()))
        }
        .clip(CircleShape).background(bg, CircleShape).border(1.dp, edge, CircleShape).press(onClick = onToggle)
        .padding(horizontal = if (landscape) 14.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (landscape) Arrangement.Center else Arrangement.Start) {
        AnimatedContent(on, transitionSpec = { (fadeIn(tween(180)) + scaleIn(tween(220), .6f)) togetherWith (fadeOut(tween(120)) + scaleOut(tween(120), .6f)) }, label = "sci") { live ->
            LIcon(if (live) "pause" else "play", size = 18.dp, tint = color)
        }
        AnimatedVisibility(open, enter = fadeIn(tween(200, delayMillis = 80)) + expandHorizontally(spring(dampingRatio = .8f, stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut(tween(120)) + shrinkHorizontally(spring(dampingRatio = .9f, stiffness = Spring.StiffnessMediumLow)), label = "scl") {
            AnimatedContent(label, transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) }, label = "sct") { text ->
                Txt(text, size = 12f, color = color, maxLines = 1, mono = true,
                    modifier = Modifier.padding(start = if (landscape) 8.dp else 6.dp))
            }
        }
    }
}

// ───────── Közlekedés (TransportControl) ─────────
/** Járműválasztó: puha, lassabb rugó, egyetlen túllendüléssel (nyitás = csukás visszafelé). */
private val TC_SPRING = spring(dampingRatio = .62f, stiffness = 140f, visibilityThreshold = .002f)
/** Becsukás utáni kiemelkedés visszarugózása (egyszer). */
private val TC_LIFT = spring(dampingRatio = .55f, stiffness = 220f, visibilityThreshold = .001f)
private val TC_PAD = 16.dp

/** Közlekedési mód választó (gyalog / kerékpár / autó, automatikus vagy kézi). */
@Composable
fun TransportControl(mode: TransportMode?, own: Boolean, manual: Boolean, demo: Boolean, modifier: Modifier, onSelect: (TransportMode?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = mode ?: TransportMode.WALK
    val expanded = (open && own) || demo
    /** A közlekedési mód ikonja. */
    fun icon(m: TransportMode) = when (m) { TransportMode.WALK -> "footprints"; TransportMode.BIKE -> "bike"; TransportMode.CAR -> "car" }
    // Nyitottság 0..1: a kinyitás és a becsukás ugyanaz a puha rugó, csak visszafelé (egyetlen ruganyos túllendüléssel)
    val progress = remember { Animatable(if (expanded) 1f else 0f) }
    var settling by remember { mutableStateOf(false) }       // a becsukás végéig a felugró réteg látszik
    val lift = remember { Animatable(1f) }                    // becsukás után egy puha „kiemelkedés”
    val glow = remember { Animatable(0f) }                    // csukás után a választott ikon még sárga, majd fehérré halványul
    LaunchedEffect(expanded) {
        if (expanded) { settling = true; glow.snapTo(0f); progress.animateTo(1f, TC_SPRING) }
        else if (progress.value > 0f) {
            var lifted = false
            progress.animateTo(0f, TC_SPRING) {
                // A rugó lecsengését nem várjuk meg: amint a buborék gyakorlatilag összecsukódott, azonnal kiemelkedik
                if (!lifted && value < .04f) {
                    lifted = true; settling = false
                    launch { glow.snapTo(1f); kotlinx.coroutines.delay(900); glow.animateTo(0f, tween(700, easing = LinearOutSlowInEasing)) }
                    launch { lift.animateTo(1.09f, tween(140, easing = FastOutSlowInEasing)); lift.animateTo(1f, TC_LIFT) }
                }
            }
            settling = false
        } else settling = false
    }
    val p = progress.value
    val pc = p.coerceIn(0f, 1f)                               // átlátszóság / szélesség alja: a rugó nem húzza 48 dp alá
    val layered = expanded || settling
    val modes = TransportMode.values()
    /** A választó egy elemének vízszintes helye. */
    fun slotX(i: Int) = 3.dp + (36.dp + 2.dp) * i
    // A kijelölő karika a választott ikonra csúszik
    val ringX by animateDpAsState(slotX(modes.indexOf(current)), spring(dampingRatio = .62f, stiffness = 260f), label = "ring")
    Box(modifier) {
        // Alap (csukott) gomb; amíg a felugró réteg látszik, el van rejtve, így nincs két egymásra rajzolt ikon
        Box(Modifier.size(48.dp).scale(lift.value).alpha(if (layered) 0f else 1f).glass(shape = CircleShape).padding(6.dp).clip(CircleShape)
            .clickable(enabled = own && !layered) { open = true }, contentAlignment = Alignment.Center) {
            LIcon(icon(current), size = 16.dp, tint = androidx.compose.ui.graphics.lerp(pal.foreground, pal.primary, glow.value)) }
        // A felugró ablak a buboréknál nagyobb (TC_PAD körben), így az árnyéka nincs levágva: nem „rezzen” a csukott gombra váltáskor
        val padPx = with(androidx.compose.ui.platform.LocalDensity.current) { TC_PAD.roundToPx() }
        if (layered) androidx.compose.ui.window.Popup(alignment = Alignment.TopStart, offset = androidx.compose.ui.unit.IntOffset(-padPx, -padPx), onDismissRequest = { open = false },
            properties = androidx.compose.ui.window.PopupProperties(focusable = !demo && expanded, dismissOnClickOutside = !demo)) {
            // Választás nélkül 2 mp után magától visszacsukódik (a súgó bemutatója kivétel)
            if (!demo && expanded) LaunchedEffect(Unit) { kotlinx.coroutines.delay(2000); open = false }
            val scope = rememberCoroutineScope()
            Box(Modifier.padding(TC_PAD).width(48.dp + 80.dp * p.coerceAtLeast(0f)).height(48.dp).glass(shape = CircleShape).clip(CircleShape)) {
                // Csukott állásban a karika és a választott ikon az első helyen ül; nyitáskor a helyükre csúsznak
                val x = 3.dp + (ringX - 3.dp) * p.coerceAtLeast(0f)
                Box(Modifier.offset(x = x, y = 6.dp).size(36.dp).background(pal.primary.copy(alpha = .14f * pc), CircleShape)
                    .border(1.dp, pal.primary.copy(alpha = .55f * pc), CircleShape))
                modes.forEachIndexed { i, m ->
                    val sel = m == current
                    val ix = if (sel) x else 3.dp + (slotX(i) - 3.dp) * p.coerceAtLeast(0f)
                    Box(Modifier.offset(x = ix, y = 6.dp).size(36.dp).alpha(if (sel) 1f else pc).clip(CircleShape)
                        .clickable(enabled = expanded) {
                            onSelect(if (manual && current == m) null else m)
                            // Előbb a karika átcsúszik az új ikonra, utána csukódik vissza
                            scope.launch { kotlinx.coroutines.delay(380); open = false }
                        }, contentAlignment = Alignment.Center) {
                        LIcon(icon(m), size = 16.dp, tint = if (sel) pal.primary else pal.foreground)
                    }
                }
            }
        }
    }
}

// ───────── Személykapszula ─────────
/**
 * Személykapszula. [active]: kijelölt (követett) – a teljes kapszula körül derengő keret (a fény és a keret a személy színével). [loading]: folyamatban (lekérés,
 * saját helyzet keresése) – a kapszula körvonalán körbefutó fény, amíg tart. [sweep]: minden növelés egy körbefutás (koppintás,
 * sikeres lekérés); utána – ha kijelölt – a keret.
 */
@Composable
fun PersonCapsule(name: String, avatar: String?, fallback: String, color: String, active: Boolean, dot: String, status: String, invite: Boolean = false,
                  recording: Boolean = false, loading: Boolean = false, sweep: Int = 0, onLongPress: (() -> Unit)? = null, onClick: () -> Unit) {
    var pressed by remember { mutableStateOf(false) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val c = if (color.startsWith("#")) parseColor(color) else pal.mutedForeground
    val shape = CircleShape
    val glow = rememberCapsuleSweep(loading, sweep)
    Row(Modifier.width(176.dp).height(72.dp).scale(if (pressed) .97f else 1f).capsuleGlow(active, glow, c)
        .shadow(11.dp, shape, ambientColor = pal.shade.copy(.45f), spotColor = pal.shade.copy(.45f))
        .clip(shape).background(pal.glassBg, shape).background(if (active) c.copy(alpha = .12f * GLOW_ALPHA) else Color.Transparent, shape).topHighlight(.08f)
        .then(if (invite) Modifier.dashedBorder(pal.glassEdge) else Modifier.border(1.dp, pal.glassEdge, shape))
        .pointerInput(Unit) { detectTapGestures(onPress = { pressed = true; tryAwaitRelease(); pressed = false }, onTap = { onClick() },
            onLongPress = { onLongPress?.let { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); it() } }) }
        .padding(start = 8.dp, end = 14.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.6.dp)) {
        Box {
            CapsuleAvatar(fallback, avatar, c, 54.dp, plus = invite)
            // Piros pont: éppen rögzítjük az útvonalát
            if (recording) Box(Modifier.align(Alignment.TopEnd).size(14.dp).background(Color(0xFFEF4444), CircleShape).border(2.dp, pal.glassStrong, CircleShape))
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
            Txt(name, size = 14f, weight = 600, maxLines = 1, modifier = Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Txt(status, size = 11f, color = pal.mutedForeground, maxLines = 1, modifier = Modifier.fillMaxWidth(), lineHeight = 16f)
            if (dot != "none") StatusDot(dot, Modifier.padding(top = 4.dp))
        }
    }
}

// ───────── Kapszula-fény: körbefutó fénycsík és kijelölő keret ─────────
/** Egy körbefutás ideje (ms). */
private const val SWEEP_MS = 550
/** A körbefutás állapota: hol tart a fénycsík (0..1 a körvonalon), és fut-e most. */
class CapsuleSweep(val progress: Animatable<Float, AnimationVector1D>, val running: State<Boolean>)

/**
 * A körbefutás vezérlése: [sweep] minden növelésére egy kör; amíg [loading], folyamatosan körbefut. A megkezdett kör mindig
 * végigér (nincs ugrás): ha közben új kört kértek (pl. megjött a lekért helyzet), még egy teljes kör jön, utána a fény megáll –
 * sikertelen lekérésnél csak a megkezdett kör fut le. A görgetéssel újra megjelenő kapszula a régi köröket nem játssza le.
 */
@Composable
fun rememberCapsuleSweep(loading: Boolean, sweep: Int): CapsuleSweep {
    val prog = remember { Animatable(0f) }
    val running = remember { mutableStateOf(false) }
    val loadingNow by rememberUpdatedState(loading)
    val sweepNow by rememberUpdatedState(sweep)
    LaunchedEffect(Unit) {
        var played = sweepNow
        while (true) {
            snapshotFlow { sweepNow > played || loadingNow }.first { it }
            running.value = true
            do {
                played = sweepNow
                prog.snapTo(0f); prog.animateTo(1f, tween(SWEEP_MS, easing = LinearEasing))
            } while (loadingNow || sweepNow > played)
            running.value = false
        }
    }
    return remember { CapsuleSweep(prog, running) }
}

/** A kapszula körvonala (pirula): felül a bal ív végétől indul, az óramutató járásával. [inset]: ennyivel beljebb (px). */
private fun capsulePath(w: Float, h: Float, inset: Float): Path {
    val l = inset; val t = inset; val rt = w - inset; val b = h - inset
    val r = (b - t) / 2f
    return Path().apply {
        moveTo(l + r, t)
        lineTo(rt - r, t)
        arcTo(androidx.compose.ui.geometry.Rect(rt - 2 * r, t, rt, b), -90f, 180f, false)
        lineTo(l + r, b)
        arcTo(androidx.compose.ui.geometry.Rect(l, t, l + 2 * r, b), 90f, 180f, false)
        close()
    }
}

/** A fény átlátszósága: minden réteg alfája ennyiszeres (lágy, nem tolakodó fény). */
private const val GLOW_ALPHA = .5f

/**
 * A fény rajzolása a kapszula fölé (a kapszulán kívülre is dereng): futás közben a körvonalon haladó fénycsík elhalványuló
 * csóvával és fénylő fejjel; nyugalomban, ha [active], a teljes kapszulát körbefogó derengő keret. A csóva egyetlen
 * folytonos vonal (a lekerekítéseken sincs illesztés vagy törés): a halványodást a kapszula közepe körüli színátmenet adja,
 * amelynek fokait a körvonal mentén mért távolság szerint számoljuk. Csak rajzol (nincs újrakomponálás).
 */
fun Modifier.capsuleGlow(active: Boolean, s: CapsuleSweep, color: Color): Modifier = this.drawWithCache {
    val inset = 1.dp.toPx()
    val path = capsulePath(size.width, size.height, inset)
    val pm = PathMeasure().apply { setPath(path, false) }
    val len = pm.length
    val mid = Offset(size.width / 2f, size.height / 2f)
    val piece = Path()
    val layers = listOf(12.dp.toPx() to .10f, 6.dp.toPx() to .28f, 2.6.dp.toPx() to 1f)        // derengés → mag
    val samples = 48
    /** Egy körvonalpont iránya a középponttól, 0..1 (a színátmenet skálája: 0 = jobbra, az óramutató járásával). */
    fun turn(d: Float): Float {
        val q = pm.getPosition(((d % len) + len) % len)
        val a = Math.toDegrees(kotlin.math.atan2((q.y - mid.y).toDouble(), (q.x - mid.x).toDouble())).toFloat()
        return ((a + 360f) % 360f) / 360f
    }
    onDrawWithContent {
        drawContent()
        if (s.running.value) {
            val head = s.progress.value * len
            val tail = len * .38f
            // A csóva egy darabban (a 0-n átnyúló rész a felső egyenesen csatlakozik, ott nincs ív)
            piece.reset()
            val a = head - tail
            if (a < 0f) { pm.getSegment(a + len, len, piece, true); pm.getSegment(0f, head, piece, false) }
            else pm.getSegment(a, head, piece, true)
            // Halványodás a megtett út szerint: a farok vége átlátszó, a fej felé erősödik
            val stops = Array(samples + 1) { i ->
                val f = i.toFloat() / samples
                turn(a + tail * f) to color.copy(alpha = GLOW_ALPHA * Math.pow(f.toDouble(), 1.6).toFloat())
            }.sortedBy { it.first }.toTypedArray()
            val brush = Brush.sweepGradient(*stops, center = mid)
            for ((w, al) in layers) drawPath(piece, brush, alpha = al, style = Stroke(w, cap = StrokeCap.Round, join = StrokeJoin.Round))
            val p = pm.getPosition(if (head >= len) len - .01f else head)
            drawCircle(color.copy(alpha = .30f * GLOW_ALPHA), 9.dp.toPx(), p)
            drawCircle(color.copy(alpha = GLOW_ALPHA), 3.6.dp.toPx(), p)
            drawCircle(Color.White.copy(alpha = .85f * GLOW_ALPHA), 1.6.dp.toPx(), p)
        } else if (active) {
            for ((w, al) in listOf(11.dp.toPx() to .08f, 6.dp.toPx() to .20f, 2.dp.toPx() to .85f))
                drawPath(path, color.copy(alpha = al * GLOW_ALPHA), style = Stroke(w, join = StrokeJoin.Round))
        }
    }
}

/** Kapszula-avatar: profilkép vagy monogram a személy színével (a kijelölés a teljes kapszula körül dereng: capsuleGlow). */
@Composable
fun CapsuleAvatar(name: String, avatar: String?, color: Color, size: androidx.compose.ui.unit.Dp, plus: Boolean = false) {
    val bmp = remember(avatar) { decodeDataUrl(avatar) }
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(pal.surfaceStrong, CircleShape)
            .then(if (plus) Modifier.dashedBorder(pal.mutedForeground, 3.dp) else Modifier.border(3.dp, color, CircleShape).edgeFade()), contentAlignment = Alignment.Center) {
            when {
                plus -> LIcon("plus", size = 24.dp, tint = pal.mutedForeground)
                bmp != null -> androidx.compose.foundation.Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize().clip(CircleShape), contentScale = androidx.compose.ui.layout.ContentScale.Crop)   // a keretig ér, a keret rárajzolódik
                else -> ShieldLetter((name.ifBlank { "?" }).take(1).uppercase(), color, size.value / 54f)
            }
        }
    }
}

/**
 * Monogram profilkép nélkül, a térkép autópályaszámaihoz (M5) hasonlóan: vastag betű, a személy színével körberajzolva
 * (sötét témában sötét, világosban fehér betűtest). Két réteg: alul a színes körvonal, felül a kitöltés. [k]: méretarány
 * az 54 dp-s kapszula-avatarhoz (kisebb avataron arányosan kisebb betű és körvonal).
 */
@Composable
fun ShieldLetter(text: String, color: Color, k: Float) {
    val f = LocalFonts.current
    val base = androidx.compose.ui.text.TextStyle(fontSize = (22f * k).sp, fontWeight = androidx.compose.ui.text.font.FontWeight(700), fontFamily = f.body)
    val halo = with(LocalDensity.current) { (6f * k).dp.toPx() }
    Box(contentAlignment = Alignment.Center) {
        androidx.compose.material3.Text(text, style = base.copy(color = color, drawStyle = Stroke(halo, join = StrokeJoin.Round)), maxLines = 1)
        androidx.compose.material3.Text(text, style = base.copy(color = if (pal.dark) Color(0xFF0B0F14) else Color.White), maxLines = 1)
    }
}

/** data: URL-ben tárolt profilkép → Bitmap (hibánál null). */
fun decodeDataUrl(url: String?): android.graphics.Bitmap? = runCatching {
    val b = android.util.Base64.decode(url!!.substringAfter("base64,"), android.util.Base64.DEFAULT); android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)
}.getOrNull()

// ───────── Térképes pont-kijelölés (célkereszt) ─────────
@Composable
fun BoxScope.PickOverlay(onCancel: () -> Unit, text: String = "Állítsd a célkeresztet a helyedre", onConfirm: () -> Unit) {
    Box(Modifier.align(Alignment.Center).size(40.dp)) {
        Box(Modifier.align(Alignment.Center).width(2.dp).fillMaxHeight().background(Color(0xFFEF4444)))
        Box(Modifier.align(Alignment.Center).height(2.dp).fillMaxWidth().background(Color(0xFFEF4444)))
        Box(Modifier.align(Alignment.Center).size(8.dp).background(Color(0xFFEF4444), CircleShape).border(1.dp, Color.White, CircleShape))
    }
    Row(Modifier.align(Alignment.TopCenter).padding(top = 8.dp, start = 12.dp, end = 12.dp).fillMaxWidth().glass(Radius2xl).padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Txt(text, Modifier.weight(1f), size = 12f, lineHeight = 16f)
        TextBtn("Mégse", onCancel, variant = Variant.Outline, small = true); TextBtn("Ide", onConfirm, small = true)
    }
}

// ───────── Személy-buborék (PersonBubble) ─────────
@Composable
fun PersonBubbleHost(person: MapPerson, people: List<MapPerson>, at: IntOffset, below: Boolean, addressAllowed: Boolean, onAllow: () -> Unit,
                     route: RouteInfo? = null, roadBusy: Boolean = false, roadFailed: Boolean = false, onRoad: () -> Unit = {}, onNavigate: () -> Unit = {}) =
    BubbleHost(person.id, at, below) { key(person.id) { PersonBubble(person, people, addressAllowed, onAllow, route, roadBusy, roadFailed, onRoad, onNavigate) } }

/** Általános térképes felugró: a megadott képernyőpont fölött (vagy alatt) lebeg, a széleken (fent, lent, balra, jobbra) a térképen belül marad, akkor is, ha a jelölő kicsúszik a képből. */
@Composable
fun BubbleHost(key: Any, at: IntOffset, below: Boolean, content: @Composable () -> Unit) {
    // Megjelenés: a webes bubble-open (160 ms: fade + 8 px csúszás + 90% → 100% méret)
    var shown by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key) { shown = true }
    val k by animateFloatAsState(if (shown) 1f else 0f, tween(160, easing = LinearOutSlowInEasing), label = "bubble")
    Box(Modifier.layout { m, c ->
        val p = m.measure(c.copy(minWidth = 0, minHeight = 0, maxWidth = minOf(c.maxWidth - 16.dp.roundToPx(), 320.dp.roundToPx())))
        val minX = 8.dp.roundToPx(); val maxX = c.maxWidth - 8.dp.roundToPx() - p.width
        val x = (at.x - p.width / 2).coerceIn(minX, maxOf(minX, maxX))
        // Függőlegesen is a térképen belül marad: ha a jelölő kicsúszik felül / alul, a buborék a szélen marad (nem tűnik el)
        val minY = 8.dp.roundToPx(); val maxY = c.maxHeight - 8.dp.roundToPx() - p.height
        // A jelölő sugara + 9 dp rés (a buborék nem lóg rá a jelölőre)
        val gap = (MARKER_DP / 2f + 9f).dp.roundToPx()
        val y = (if (below) at.y + gap else at.y - gap - p.height).coerceIn(minY, maxOf(minY, maxY))
        layout(c.maxWidth, c.maxHeight) { p.place(x, y) }
    }) {
        Box(Modifier.graphicsLayer {
            alpha = k; val sc = .9f + .1f * k; scaleX = sc; scaleY = sc
            translationY = (1f - k) * 8.dp.toPx() * (if (below) -1f else 1f)
            transformOrigin = TransformOrigin(.5f, if (below) 0f else 1f)
        }) { content() }
    }
}

/** Info buborék egy személyről: cím, sebesség, akku, mióta áll, útvonal hozzá. */
@Composable
fun PersonBubble(person: MapPerson, people: List<MapPerson>, addressAllowed: Boolean, onAllow: () -> Unit,
                 route: RouteInfo? = null, roadBusy: Boolean = false, roadFailed: Boolean = false, onRoad: () -> Unit = {}, onNavigate: () -> Unit = {}) {
    val clock by rememberClock()
    val self = people.firstOrNull { it.isSelf }
    // Egymás mellett álló készülékeknél a csoport közös pontját kérdezzük le, nem a személy saját GPS-pontját
    val spot = hu.ourplace.app.domain.sharedAddressPoint(person.id, people.filter { it.online || it.id == person.id }.mapNotNull { m ->
        m.points.lastOrNull()?.let { hu.ourplace.app.domain.AddressSpot(m.id, LatLng(it.lat, it.lng), m.stoppedSince != null) } })
    val radius = if ((spot?.members?.size ?: 0) > 1) 1.0 else 6.0
    val last = person.points.lastOrNull(); val own = self?.points?.lastOrNull()
    // Gyorsítótárból azonnal: újranyitáskor / ugyanott nincs villanás és felesleges kérés
    var address by remember { mutableStateOf(spot?.let { hu.ourplace.app.data.cachedAddress(it.at.lat, it.at.lng, radius) }) }
    var done by remember { mutableStateOf(address != null) }
    var addrAt by remember { mutableStateOf<LatLng?>(spot?.at?.takeIf { address != null }) }
    var lastQuery by remember { mutableStateOf<Triple<Double, Double, Long>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val spotNow by rememberUpdatedState(spot)
    val radiusNow by rememberUpdatedState(radius)
    var queriedMembers by remember { mutableStateOf(spot?.members) }
    // Egyetlen, végig élő ciklus: a korábbi, másodpercenként újraindított effekt megszakította a futó lekérést, és a megszakítást hibaként
    // kezelte („Cím nem elérhető”), miközben a cím épp megérkezett volna.
    LaunchedEffect(addressAllowed) {
        if (!addressAllowed) return@LaunchedEffect
        while (true) {
            val s = spotNow
            if (s != null) {
                val p = s.at
                val q = lastQuery; val now = System.currentTimeMillis()
                val moved = q == null || distanceMeters(LatLng(q.first, q.second), LatLng(p.lat, p.lng)) >= 8 || s.members != queriedMembers
                if ((moved || failed) && (q == null || now - q.third >= (if (failed) 5000 else 15000))) {
                    lastQuery = Triple(p.lat, p.lng, now); queriedMembers = s.members
                    try {
                        val a = hu.ourplace.app.data.lookupAddress(p.lat, p.lng, radiusNow)
                        failed = false; address = a; addrAt = LatLng(p.lat, p.lng); done = true
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: Exception) {
                        // Átmeneti hibánál a közelről (≤150 m) származó korábbi cím marad látható; „nincs adat” esetén nem próbálkozunk újra ugyanott
                        failed = e !is hu.ourplace.app.data.NoAddress; done = true
                        val at = addrAt
                        if (e is hu.ourplace.app.data.NoAddress || at == null || distanceMeters(at, LatLng(p.lat, p.lng)) > 150) address = null
                    }
                }
            }
            delay(1000)
        }
    }
    val moving = person.stoppedSince == null && person.speed != null
    val distance = if (!person.isSelf && own != null && last != null) distanceMeters(LatLng(own.lat, own.lng), LatLng(last.lat, last.lng)) else null
    Column(Modifier.widthIn(min = 144.dp).glass(12.dp).padding(horizontal = 10.dp, vertical = 8.dp).then(if (addressAllowed) Modifier else Modifier.clickable(onClick = onAllow)), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LIcon("battery", size = 12.dp); Txt(person.battery?.let { "$it%" } ?: "–", size = 11f)
            if (!person.isSelf) { Txt("·", size = 11f); Txt(if (distance == null) "–" else if (distance < 1000) "${Math.round(distance)} m" else "%.1f km".format(Locale.US, distance / 1000).replace('.', ','), size = 11f) }
        }
        if (addressAllowed) {
            Txt(address?.title ?: if (done) "Cím nem elérhető" else "Cím keresése…", size = 12f, weight = 600, maxLines = 1, align = TextAlign.Center, lineHeight = 16f, modifier = Modifier.padding(vertical = 3.dp))
            address?.near?.let { Txt(it, size = 11f, color = pal.mutedForeground, align = TextAlign.Center) }
        } else PPButton(onAllow, variant = Variant.Ghost, small = true, height = 24.dp) { LIcon("map-pin", size = 12.dp, tint = it); Spacer(Modifier.width(4.dp)); BtnText("Cím lekérése", it, true) }
        // „Találjanak el hozzám”: a személy kéri, hogy rátaláljunk – a legrövidebb út hozzá az ő színével rajzolódik
        if (person.meeting && !person.isSelf) {
            val c = parseColor(person.color); val box = RoundedCornerShape(10.dp)
            Column(Modifier.padding(top = 6.dp).fillMaxWidth().clip(box).background(c.copy(alpha = .16f), box).border(1.dp, c.copy(alpha = .5f), box)
                .clickable(onClick = onNavigate).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) { LIcon("route", size = 12.dp, tint = c); Txt("Találj meg!", size = 11f, weight = 700, color = c) }
                Txt(if (route == null) "Várom a helyzeteket…" else "${formatMeters(route.meters)} · ${if (route.road) "gyalog, úton" else "légvonalban"}", size = 12f, weight = 600, align = TextAlign.Center)
                if (route != null && !route.road) {
                    PPButton(onRoad, Modifier.padding(top = 4.dp), variant = Variant.Outline, small = true, height = 24.dp, enabled = !roadBusy) {
                        LIcon("footprints", size = 12.dp, tint = it); Spacer(Modifier.width(4.dp)); BtnText(if (roadBusy) "Keresem…" else "Gyalogút", it, true) }
                    Txt("Külső útvonalszerverrel", size = 10f, color = pal.mutedForeground, align = TextAlign.Center, lineHeight = 13f, modifier = Modifier.padding(top = 3.dp))
                }
                // Koppintás a kártyán / a gombon: navigáció a személyhez (jármű választása, majd indítás a tervezőben)
                PPButton(onNavigate, Modifier.padding(top = 4.dp), small = true, height = 28.dp) {
                    LIcon("navigation", size = 12.dp, tint = it); Spacer(Modifier.width(4.dp)); BtnText("Navigáció hozzá", it, true) }
                if (roadFailed) Txt("Útvonal nem elérhető", size = 10f, color = pal.mutedForeground, align = TextAlign.Center)
            }
        }
        // ── Tartózkodás: hol és mióta van, honnan jött; úton: mióta és honnan indult (bármely helyen; mentett helyen a nevével) ──
        val day = remember { java.text.SimpleDateFormat("MM.dd", Locale.US) }; val time = remember { java.text.SimpleDateFormat("HH:mm", Locale.US) }
        /** Időpont: ma csak óra:perc, más napon dátummal; becsült időnél (ritka mérés) „~”. */
        fun at(t: Long, approx: Boolean = false) = (if (approx) "~" else "") +
            (if (day.format(java.util.Date(t)) == day.format(java.util.Date(clock))) "" else day.format(java.util.Date(t)) + " ") + time.format(java.util.Date(t))
        val stay = person.stay
        val prev = person.prevStay?.takeIf { it.left != null && clock - it.left < 24 * 3_600_000L }
        // Az előző hely címe (ha nem mentett hely): a megnyitott buborékhoz egyszer lekérve, gyorsítótárból azonnal
        var prevAddr by remember(prev?.lat, prev?.lng) { mutableStateOf(prev?.takeIf { it.name == null }?.let { hu.ourplace.app.data.cachedAddress(it.lat, it.lng, 30.0)?.title }) }
        LaunchedEffect(prev?.lat, prev?.lng, addressAllowed) {
            val pv = prev ?: return@LaunchedEffect
            if (pv.name != null || prevAddr != null || !addressAllowed) return@LaunchedEffect
            prevAddr = runCatching { hu.ourplace.app.data.lookupAddress(pv.lat, pv.lng, 30.0).title }.getOrNull()
        }
        // A tartózkodás megbízhatóbb a szűrő „mióta áll” jelzésénél (az bent járkálva újraindul): ha van, az áll helyette
        if (stay == null) Txt(stopLabel(person.stoppedSince, clock, moving), size = 11f, color = pal.mutedForeground)
        if (stay != null) Txt("${stay.name ?: "Itt"}: ${at(stay.since, stay.approx)} óta", size = 11f, weight = 600)
        else if (person.prevStay == null) person.place?.takeIf { it.left == null || clock - it.left < 24 * 3_600_000L }?.let { v ->
            // régebbi verziójú társ: csak a mentett helyes adat jön
            Txt(if (v.left == null) "${v.name}: ${at(v.since)} óta" else "${v.name}: ${at(v.since)} – ${at(v.left)}", size = 11f, weight = 600)
        }
        if (prev != null) {
            val label = prev.name ?: prevAddr ?: last?.let { l ->
                val dm = distanceMeters(LatLng(prev.lat, prev.lng), LatLng(l.lat, l.lng))
                (if (dm < 1000) "${Math.round(dm)} m" else "%.1f km".format(Locale.US, dm / 1000).replace('.', ',')) + "-re innen"
            } ?: "előző hely"
            if (stay == null) {
                // Úton: mióta (az indulás óta), honnan és mikor indult – lekérés nélkül is, ahogy a telefona elküldi
                val m = ((clock - prev.left!!) / 60_000).coerceAtLeast(0)
                val since = if (m < 60) "$m perce" else "${m / 60} ó ${m % 60} p óta"
                Txt("Úton: ${if (prev.leftApprox) "~" else ""}$since", size = 11f, weight = 600)
                Txt("Indult: $label, ${at(prev.left!!, prev.leftApprox)}", size = 11f, color = pal.mutedForeground, align = TextAlign.Center, lineHeight = 15f)
            } else if (distanceMeters(LatLng(prev.lat, prev.lng), LatLng(stay.lat, stay.lng)) < 150 || (prev.name != null && prev.name == stay.name)) {
                // Ugyanoda tért vissza (pl. otthonról el és vissza): az előző (ugyanitteni) tartózkodás helyett a távollét a hasznos
                Txt("Távol: ${at(prev.left!!, prev.leftApprox)} – ${at(stay.since, stay.approx)}", size = 11f, color = pal.mutedForeground,
                    align = TextAlign.Center, lineHeight = 15f)
            } else Txt("Előtte: $label · ${at(prev.since, prev.approx)} – ${at(prev.left!!, prev.leftApprox)}", size = 11f, color = pal.mutedForeground,
                align = TextAlign.Center, lineHeight = 15f)
        }
    }
}

// ───────── Súgóbuborékok (kompakt, üveges, nyíllal) ─────────
/** Egy súgólépés: rövid szöveg és hogy mire mutat (share, brand, settings, mapbtns, marker, transport, search, address, rail, info = nyíl nélkül). */
data class Hint(val text: String, val place: String)

/** A súgó változata: ha a tartalom bővül, a már végigment / kihagyott súgó egyszer újra elindul (MapScreen). */
const val HINTS_VERSION = 3

/** A teljes app rövid bemutatója, a képernyőn fentről lefelé haladva; bármikor kihagyható, a Beállítások → Súgó újraindítja. */
val HINTS = listOf(
    Hint("Dupla koppintás a néven: színtéma", "brand"),
    Hint("Megosztás be/ki", "share"),
    Hint("Beállítások. A szám: hány társ online", "settings"),
    Hint("Iránytű: észak vagy menetirány. Nap/hold: világos vagy sötét", "mapbtns"),
    Hint("Rétegek: térkép vagy műholdkép. Műholdképnél alul a forrás – koppintva a teljes lista", "layers"),
    Hint("Jelölőre koppintva: adatok. Hosszan nyomva: szín", "marker"),
    Hint("Közlekedési mód: magától vált, vagy válassz", "transport"),
    Hint("Útvonaltervező: cím, kedvenc, társ, több megálló", "search"),
    Hint("Cím: csak a megnyitott jelölő helye megy a keresőhöz", "address"),
    Hint("Koppints egy társra: követed, vagy lekéred a helyzetét", "rail"),
    Hint("Hosszan nyomva: csillag, rögzítés, mentett utak; a sajátodon a Napló", "rail"),
    Hint("Ha egy társ elindul, értesítést kapsz", "info"),
    Hint("Navigációnál: sebességtábla hosszan – határjelzés; érkezési sáv – lépések", "info"),
    Hint("Magától frissül. Súgó: Beállítások → Súgó", "info"),
)

/**
 * Bemutató buborékok az első indításnál (lépésenként). A közlekedés-választónál és a jelölőnél mini-bemutató fut:
 * [onDemo] a közlekedés-választót nyitja-csukja, [onRingDemo] a saját jelölőn a hosszú nyomást (színválasztó) mutatja.
 */
@Composable
fun BoxScope.HintBubbles(step: Int, onNext: () -> Unit, onSkip: () -> Unit, onDemo: (Boolean) -> Unit, onRingDemo: (Boolean) -> Unit) = BoxWithConstraints(Modifier.matchParentSize()) {
    val hint = HINTS.getOrNull(step) ?: return@BoxWithConstraints
    val fullH = maxHeight
    LaunchedEffect(hint.place == "transport") {
        if (hint.place != "transport") return@LaunchedEffect
        try { while (true) { delay(750); onDemo(true); delay(1000); onDemo(false) } } finally { onDemo(false) }
    }
    LaunchedEffect(hint.place == "marker") {
        if (hint.place != "marker") return@LaunchedEffect
        try { while (true) { delay(700); onRingDemo(true); delay(2300); onRingDemo(false); delay(900) } } finally { onRingDemo(false) }
    }
    val land = isLandscapeLayout()
    val cfg = LocalConfiguration.current
    val d = LocalDensity.current
    val ld = androidx.compose.ui.unit.LayoutDirection.Ltr
    val insT = with(d) { WindowInsets.safeDrawing.getTop(this).toDp() }; val insB = with(d) { WindowInsets.safeDrawing.getBottom(this).toDp() }
    val insL = with(d) { WindowInsets.safeDrawing.getLeft(this, ld).toDp() }; val insR = with(d) { WindowInsets.safeDrawing.getRight(this, ld).toDp() }
    val mT = maxOf(8.dp, insT); val mB = maxOf(8.dp, insB); val mL = maxOf(8.dp, insL); val mR = maxOf(8.dp, insR)
    // Elhelyezés és nyíl a webes .hint-* szabályok szerint (álló és fekvő elrendezésben)
    val place = hint.place
    val align: Alignment; val pad: PaddingValues
    var arrowAlign = Alignment.TopStart; var arrowX = 0.dp; var arrowY = 0.dp; var arrowDeg = 45f; var arrow = place != "info"
    when {
        // a márkanév balra fent; a beállítások gomb jobbra fent (44 dp, a széltől 9 dp); a térképgomboknál a nyíl a két gomb közé mutat
        !land && place == "brand" -> { align = Alignment.TopStart; pad = PaddingValues(start = 16.dp, top = insT + 56.dp); arrowAlign = Alignment.TopStart; arrowX = 40.dp; arrowY = (-6.4).dp; arrowDeg = 45f }
        !land && place == "settings" -> { align = Alignment.TopEnd; pad = PaddingValues(end = 12.dp, top = insT + 56.dp); arrowAlign = Alignment.TopEnd; arrowX = (-13.4).dp; arrowY = (-6.4).dp; arrowDeg = 45f }
        // a térkép jobb felső gombjai (iránytű, alatta nap / hold): a buborék balra tőlük, a nyíl jobbra a nap / hold gombra mutat
        !land && place == "mapbtns" -> { align = Alignment.TopEnd; pad = PaddingValues(end = 77.dp, top = insT + 94.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 18.4.dp; arrowDeg = 135f }
        // a rétegváltó gomb a nap / hold alatt (52 dp-vel lejjebb): a buborék balra tőle, a nyíl rá mutat
        !land && place == "layers" -> { align = Alignment.TopEnd; pad = PaddingValues(end = 77.dp, top = insT + 146.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 18.4.dp; arrowDeg = 135f }
        // a saját jelölő a térkép közepén: a buborék fölötte, a kinyíló színválasztó (80 dp sugarú kör) fölött marad, a nyíl lefelé mutat
        !land && place == "marker" -> {
            val mapTop = insT + 58.dp; val mapBottom = fullH - 92.dp - maxOf(15.2.dp, insB + 8.dp)
            val centerY = (mapTop + mapBottom) / 2
            align = Alignment.BottomCenter; pad = PaddingValues(bottom = (fullH - centerY + 105.dp).coerceAtLeast(0.dp)); arrowAlign = Alignment.BottomCenter; arrowY = 6.4.dp; arrowDeg = 225f
        }
        // az útvonaltervező buborék a térkép jobb alsó sarkában (a közlekedés-választó tükörképe)
        !land && place == "search" -> { align = Alignment.BottomEnd; pad = PaddingValues(end = 16.dp, bottom = 168.dp); arrowAlign = Alignment.BottomEnd; arrowX = (-25.6).dp; arrowY = 6.4.dp; arrowDeg = 225f }
        // a kapszula a fejléc jobb oldalán, a beállítások gomb előtt: a nyíl a közepére mutat
        !land && place == "share" -> { align = Alignment.TopEnd; pad = PaddingValues(end = 16.dp, top = insT + 56.dp); arrowAlign = Alignment.TopEnd; arrowX = (-61).dp; arrowY = (-6.4).dp; arrowDeg = 45f }
        !land && place == "transport" -> { align = Alignment.BottomStart; pad = PaddingValues(start = 16.dp, bottom = 168.dp); arrowAlign = Alignment.BottomStart; arrowX = 25.6.dp; arrowY = 6.4.dp; arrowDeg = 225f }
        !land && place == "rail" -> { align = Alignment.BottomStart; pad = PaddingValues(start = 16.dp, bottom = 120.dp); arrowAlign = Alignment.BottomStart; arrowX = 32.dp; arrowY = 6.4.dp; arrowDeg = 225f }
        !land && place == "address" -> { align = Alignment.BottomCenter; pad = PaddingValues(bottom = 128.dp); arrowAlign = Alignment.BottomCenter; arrowY = 6.4.dp; arrowDeg = 225f }
        !land -> { align = Alignment.TopCenter; pad = PaddingValues(top = (cfg.screenHeightDp * 0.4f).dp); arrowAlign = Alignment.BottomCenter; arrowY = 6.4.dp; arrowDeg = 225f }
        // fekvő mód: a jobb oldali sávban fentről márkanév, megosztás-kapszula, beállítások (a buborék balra, a nyíl jobbra mutat)
        place == "brand" -> { align = Alignment.TopEnd; pad = PaddingValues(top = mT, end = mR + 176.dp + 14.4.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 16.dp; arrowDeg = 135f }
        place == "share" -> { align = Alignment.TopEnd; pad = PaddingValues(top = mT + 48.dp, end = mR + 176.dp + 14.4.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 16.dp; arrowDeg = 135f }
        place == "settings" -> { align = Alignment.TopEnd; pad = PaddingValues(top = mT + 100.dp, end = mR + 176.dp + 14.4.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 16.dp; arrowDeg = 135f }
        place == "mapbtns" -> { align = Alignment.TopEnd; pad = PaddingValues(top = mT + 44.dp, end = mR + 256.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 18.4.dp; arrowDeg = 135f }
        place == "layers" -> { align = Alignment.TopEnd; pad = PaddingValues(top = mT + 96.dp, end = mR + 256.dp); arrowAlign = Alignment.TopEnd; arrowX = 6.4.dp; arrowY = 18.4.dp; arrowDeg = 135f }
        // fekvő módban a jelölő fölött nincs hely: a térkép bal felső sarkában, nyíl nélkül (a bemutató a közepén látszik)
        place == "marker" -> { align = Alignment.TopStart; pad = PaddingValues(start = mL + 12.dp, top = mT + 8.dp); arrow = false }
        place == "search" -> { align = Alignment.BottomEnd; pad = PaddingValues(end = mR + 197.dp, bottom = mB + 73.6.dp); arrowAlign = Alignment.BottomEnd; arrowX = (-30.4).dp; arrowY = 6.4.dp; arrowDeg = 225f }
        place == "transport" -> { align = Alignment.BottomStart; pad = PaddingValues(start = mL + 12.dp, bottom = mB + 73.6.dp); arrowAlign = Alignment.BottomStart; arrowX = 25.6.dp; arrowY = 6.4.dp; arrowDeg = 225f }
        place == "rail" -> { align = Alignment.BottomEnd; pad = PaddingValues(end = mR + 176.dp + 14.4.dp, bottom = mB + 16.dp); arrowAlign = Alignment.BottomEnd; arrowX = 6.4.dp; arrowY = (-38.4).dp; arrowDeg = 135f }
        place == "address" -> { align = Alignment.BottomCenter; pad = PaddingValues(end = 192.dp, bottom = mB + 73.6.dp); arrowAlign = Alignment.BottomCenter; arrowY = 6.4.dp; arrowDeg = 225f }
        else -> { align = Alignment.TopCenter; pad = PaddingValues(top = (cfg.screenHeightDp * 0.4f).dp, end = 192.dp); arrowAlign = Alignment.BottomCenter; arrowY = 6.4.dp; arrowDeg = 225f }
    }
    val shape = RoundedCornerShape(16.dp)
    val maxW = minOf(240f, cfg.screenWidthDp - 32f).dp
    Box(Modifier.align(align).padding(pad).widthIn(max = maxW)) {
        AnimatedContent(step, transitionSpec = { (fadeIn(tween(260)) + scaleIn(tween(260), 0.98f)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false) { _, _ -> harmonika() } }, label = "hint") { st ->
            val h = HINTS[st]
            Box {
                Column(Modifier.shadow(10.dp, shape).clip(shape).background(pal.glassStrong, shape).topHighlight(.08f).border(1.dp, pal.glassEdge, shape).padding(horizontal = 12.8.dp, vertical = 10.4.dp)) {
                    Txt(h.text, size = 12f, lineHeight = 16.5f)
                    Row(Modifier.padding(top = 8.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Txt("Kihagyás", size = 11f, color = pal.mutedForeground, underline = true, modifier = Modifier.clickable(onClick = onSkip))
                        Box(Modifier.clip(CircleShape).background(pal.primary, CircleShape).clickable(onClick = onNext).padding(horizontal = 11.2.dp, vertical = 4.dp)) {
                            Txt(if (st + 1 < HINTS.size) "Tovább ${st + 1}/${HINTS.size}" else "Értem", size = 11.5f, weight = 600, color = pal.primaryForeground) }
                    }
                }
                // Nyíl: 0,7 rem-es elforgatott négyzet, csak két éle kerettel (a webes ::before); az általános tudnivalóknál nincs
                val edge = pal.glassEdge; val fillC = pal.glassStrong
                if (arrow) Box(Modifier.align(arrowAlign).offset(arrowX, arrowY).size(11.2.dp).rotate(arrowDeg).drawBehind {
                    drawRect(fillC)
                    drawLine(edge, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()); drawLine(edge, Offset(0f, 0f), Offset(0f, size.height), 1.dp.toPx())
                })
            }
        }
    }
}

// ───────── Értesítések: felugró sávok fent (mint a navigáció utasításai) ─────────
/**
 * Az alkalmazás értesítései felülről beúszó sávként jelennek meg (ugyanaz a forma, mint a navigáció manőver-sávja):
 * ikon a fajta színében, szöveg, opcionális gomb. Koppintásra vagy az idő lejártával felúszva eltűnnek.
 */
@Composable
fun BoxScope.ToastHost(toasts: androidx.compose.runtime.snapshots.SnapshotStateList<ToastMsg>) {
    Column(Modifier.align(Alignment.TopCenter).windowInsetsPadding(SafeInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .padding(top = 6.dp, start = 9.dp, end = 9.dp).widthIn(max = 560.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        toasts.takeLast(3).forEach { t ->
            // Csoportos értesítés: ugyanaz a sáv marad (nem úszik ki-be), csak a szövege cserélődik, és az ideje újraindul
            key(t.group ?: t) {
                val vis = remember { androidx.compose.animation.core.MutableTransitionState(false) }
                val cur by rememberUpdatedState(t)
                LaunchedEffect(t) { vis.targetState = true; delay(t.ms); vis.targetState = false }
                LaunchedEffect(vis.currentState, vis.isIdle) { if (vis.isIdle && !vis.currentState && !vis.targetState) toasts.remove(cur) }
                AnimatedVisibility(vis, enter = slideInVertically(tween(280)) { -it } + fadeIn(tween(200)), exit = slideOutVertically(tween(220)) { -it } + fadeOut(tween(180))) {
                    val shape = RoundedCornerShape(22.dp)
                    val (icon, tint) = when (t.kind) {
                        "success" -> "check" to pal.signal; "error" -> "x" to pal.destructive; "warning" -> "bell" to pal.warn; else -> (t.icon ?: "bell") to pal.primary
                    }
                    Row(Modifier.fillMaxWidth().shadow(18.dp, shape, ambientColor = pal.shade.copy(.7f), spotColor = pal.shade.copy(.7f)).clip(shape).background(pal.glassStrong, shape)
                        .topHighlight(.10f).border(1.dp, pal.glassEdge, shape).clickable { vis.targetState = false }.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = .18f)), contentAlignment = Alignment.Center) {
                            LIcon(t.icon ?: icon, size = 20.dp, tint = tint) }
                        Column(Modifier.weight(1f)) {
                            Txt(t.text, size = 14f, weight = 600, lineHeight = 18f)
                            t.description?.let { Txt(it, size = 12.5f, color = pal.mutedForeground, lineHeight = 17f) }
                        }
                        t.action?.let { (label, act) -> PPButton({ act(); vis.targetState = false }, small = true) { BtnText(label, it, true) } }
                    }
                }
            }
        }
    }
}

// ───────── Google-kép forrásmegjelölése ─────────
/**
 * A Google-kép kötelező forrásmegjelölése röviden: a „Google” mindig látszik, mellette „Adatforrások” – koppintásra a
 * térképen belül kinyílik a teljes lista (a Google a látott területre adja), újabb koppintásra becsukódik. A Google
 * irányelvei kis képernyőre ezt a megoldást engedik.
 */
@Composable
private fun GoogleSources(full: String, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (open) Box(Modifier.widthIn(max = 300.dp).glass(12.dp).press { open = false }.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Txt(full, size = 11f, color = pal.foreground, lineHeight = 15f, align = TextAlign.Center)
        }
        Row(Modifier.clip(RoundedCornerShape(10.dp)).background(pal.shade.copy(alpha = .35f)).press { open = !open }.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Txt("Google", size = 10f, weight = 700, color = Color.White)
            Txt(" · Adatforrások", size = 10f, color = Color.White.copy(alpha = .85f))
        }
    }
}
