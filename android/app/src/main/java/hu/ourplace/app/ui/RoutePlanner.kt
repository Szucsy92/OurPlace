// ══════════════════════════════════════════════════════════════════════════════
// RoutePlanner.kt — Útvonaltervező és navigációs felület
//
// A térkép jobb alsó sarkában lévő nagyítós buborék nyitja a tervezőt: a billentyűzettel együtt felemelkedő lap,
// benne a keresés (cím, hely, saját helyek, szobatársak, pont a térképen), a megállók (húzással átrendezhetők),
// a jármű (autó, teherautó, gyalog, kerékpár), a fizetős utak kerülése és a kapott útvonal-változatok. Navigáció
// közben fent a felugró manőver-sáv (ikon, távolság, utasítás), lent az érkezés és a vezérlők.
//
// Részei:
//   • SearchBubble – a nagyítós buborék
//   • RoutePlannerSheet – a tervező lap (keresés, koordináta / Google Maps / Waze link, megállók, beállítások,
//     változatok, indítás; mentés mód: Otthon / Munkahely / kedvenc)
//   • QuickChips / FrequentCard – Otthon, Munkahely, autó (parkoló), gyakori hely mentésének ajánlása
//   • StopList – megállók (húzható, csillagozható)
//   • RouteCard – egy útvonal-változat
//   • TruckEditor – a teherautó adatai
//   • NavBanner – a következő manőver (fent)
//   • NavBar – érkezés, hang, leállítás (lent)
//   • NavSettingsPanel / MapSourcePanel / FavoritesPanel – a Beállítások nézetei
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.data.PlaceHit
import hu.ourplace.app.data.searchPlaces
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import hu.ourplace.app.domain.*
import hu.ourplace.app.location.ActiveNav
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** A teljes lap becsült magassága pixelben, amíg még nem mértük. */
private fun estFullHeightPx(d: androidx.compose.ui.unit.Density): Int = (d.density * 520).toInt()

/** Úticél-jelölt a szobatársak közül (név, szín, pillanatnyi hely). */
data class PersonTarget(val name: String, val color: String, val at: LatLng)

// ───────── A nagyítós buborék ─────────
@Composable
fun SearchBubble(hasPlan: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp).glass(shape = CircleShape).then(if (hasPlan) Modifier.indicator(true) else Modifier).clip(CircleShape).press(onClick = onClick),
        contentAlignment = Alignment.Center) {
        LIcon("search", size = 20.dp, tint = if (hasPlan) pal.primary else pal.foreground)
    }
}

// ───────── A tervező lap ─────────
@Composable
fun RoutePlannerSheet(people: List<PersonTarget>, compact: Boolean, onCompact: (Boolean) -> Unit, onClose: () -> Unit, onPickOnMap: () -> Unit, onStart: () -> Unit,
                      modifier: Modifier = Modifier) {
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val nav = g.navigator
    val plan by nav.plan.collectAsState(); val prefs by g.prefs.collectAsState(); val places by g.places.collectAsState()
    val me by g.engine.state.collectAsState()
    val focus = LocalFocusManager.current
    val fr = remember { FocusRequester() }
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<PlaceHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchErr by remember { mutableStateOf<String?>(null) }
    var truckOpen by remember { mutableStateOf(false) }
    val favs by nav.favorites.collectAsState(); val visits by nav.visits.collectAsState()
    /** Hely mentése mód (Otthon / Munkahely / kedvenc): a következő választott találat mentődik, nem megálló lesz. */
    var assign by remember { mutableStateOf<FavKind?>(null) }
    var linkHit by remember { mutableStateOf<CoordHit?>(null) }
    val vehicle by nav.planVehicle.collectAsState()
    val shape = RoundedCornerShape(Radius2xl)
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.72f).dp

    // Üres tervezőnél azonnal a keresőmezőbe ugrunk (a billentyűzettel együtt felemelkedik a lap)
    LaunchedEffect(Unit) { if (plan.stops.isEmpty() && !compact) { delay(150); runCatching { fr.requestFocus() } } }
    // Üres tervezőt nincs mit összecsukni
    LaunchedEffect(plan.stops.isEmpty()) { if (plan.stops.isEmpty() && compact) onCompact(false) }
    val canCompact = plan.stops.isNotEmpty()
    // ── Valós idejű húzás: a lap követi az ujjat; elengedéskor (vagy suhintásra) kompaktba csukódik / kinyílik ──
    val scope = rememberCoroutineScope()
    val dens = LocalDensity.current
    val offset = remember { Animatable(0f) }                     // a lap lefelé tolása (px)
    var fullH by remember { mutableIntStateOf(0) }; var compactH by remember { mutableIntStateOf(0) }
    var pullUp by remember { mutableStateOf(false) }             // kompaktból felfelé húzás: közben a teljes lap látszik
    var dragging by remember { mutableStateOf(false) }
    val showFull = !compact || pullUp
    /** A navigációs sáv lenyitható magassága (teljes − tömör). */
    fun span() = ((if (fullH > 0) fullH else (estFullHeightPx(dens))) - (if (compactH > 0) compactH else with(dens) { 76.dp.roundToPx() })).toFloat().coerceAtLeast(1f)
    val tracker = remember { VelocityTracker() }
    var total by remember { mutableFloatStateOf(0f) }
    val dragMod = Modifier.pointerInput(canCompact, compact) {
        if (!canCompact) return@pointerInput
        detectVerticalDragGestures(
            onDragStart = {
                tracker.resetTracking(); total = 0f; dragging = true; focus.clearFocus()
                scope.launch { if (compact) { pullUp = true; offset.snapTo(span()) } else offset.snapTo(0f) }
            },
            onDragEnd = {
                val v = tracker.calculateVelocity().y; val d = span()
                // suhintás (gyors mozdulat) az iránya szerint dönt; lassú húzásnál a megtett út
                val toCompact = when { v > 1100f -> true; v < -1100f -> false; else -> offset.value > d * (if (compact) 0.7f else 0.35f) }
                scope.launch {
                    if (toCompact) { offset.animateTo(d, spring(dampingRatio = .9f, stiffness = 500f)); onCompact(true); pullUp = false; offset.snapTo(0f) }
                    else { offset.animateTo(0f, spring(dampingRatio = .85f, stiffness = 500f)); onCompact(false); pullUp = false }
                    dragging = false
                }
            },
            onDragCancel = { scope.launch { offset.animateTo(if (compact) span() else 0f); if (compact) { pullUp = false; offset.snapTo(0f) }; dragging = false } },
        ) { ch, dy ->
            ch.consume(); total += dy
            tracker.addPosition(ch.uptimeMillis, androidx.compose.ui.geometry.Offset(0f, total))
            scope.launch { offset.snapTo((offset.value + dy).coerceIn(0f, span() + with(dens) { 24.dp.toPx() })) }
        }
    }
    // Keresés gépelés közben (250 ms szünet után; a szolgáltatót nem terheljük minden betűvel)
    LaunchedEffect(query) {
        val q = query.trim(); searchErr = null; linkHit = null
        // Koordináta, Google Maps / Waze link: azonnal (rövid linknél kibontás után), névkeresés nélkül
        parseCoordinates(q)?.let { linkHit = it; hits = emptyList(); searching = false; return@LaunchedEffect }
        // Bármilyen térkép- / navigációs link vagy Plus Code: kibontás, és ha nincs benne koordináta, a helynevére keresünk.
        // Ha így sem jön ki hely, panasz nélkül a linken kívüli szövegre keres tovább (alább).
        var nameQuery = q
        if (looksLikeLink(q)) {
            searching = true; hits = emptyList()
            val found = runCatching { hu.ourplace.app.data.placeFromLink(q, me.point) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
            if (found != null) { linkHit = found; searching = false; return@LaunchedEffect }
            nameQuery = q.replace(Regex("\\S+://\\S+"), " ").replace(Regex("\\s+"), " ").trim()
            if (nameQuery.length < 3) { searching = false; return@LaunchedEffect }
        }
        if (nameQuery.length < 3) { hits = emptyList(); searching = false; return@LaunchedEffect }
        delay(250); searching = true
        // Új gépelés megszakítja az előző keresést: ez nem hiba, nem írjuk ki. A részeredmények azonnal megjelennek.
        runCatching { searchPlaces(nameQuery, me.point) { partial -> hits = partial } }.onSuccess { hits = it }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; searchErr = it.message?.takeIf { m -> m.any { c -> c in "áéíóöőúüű" } } ?: "A kereső most nem elérhető" }
        searching = false
    }
    /** Megálló hozzáadása az útvonalhoz. */
    fun add(name: String, at: LatLng) {
        val a = assign
        if (a != null) { nav.saveFavorite(a, if (a == FavKind.STAR) name else a.label, at); g.toast("success", "${a.label} mentve: $name"); assign = null }
        else nav.addStop(name, at)
        query = ""; hits = emptyList(); linkHit = null; focus.clearFocus()
    }
    /** Koordináta-találat neve (ha nincs, a koordináták). */
    fun coordName(h: CoordHit) = h.name ?: String.format(Locale.US, "%.5f, %.5f", h.lat, h.lng)

    Column(modifier.fillMaxWidth().graphicsLayer { translationY = offset.value }.heightIn(max = maxH)
        .onSizeChanged { if (!dragging && !offset.isRunning) { if (showFull) fullH = it.height else compactH = it.height } }
        .shadow(28.dp, shape, ambientColor = pal.shade.copy(.9f), spotColor = pal.shade.copy(.9f))
        .clip(shape).background(pal.glassStrong, shape).topHighlight(.10f).border(1.dp, pal.glassEdge, shape)
        .then(if (dragging || offset.isRunning || pullUp) Modifier else Modifier.animateContentSize(harmonika()))
        .then(if (compact) dragMod else Modifier)) {
        // ── Fogantyú + fejléc: lefelé húzva kompakt nézet (a térkép nagy része látszik), felfelé / koppintásra vissza ──
        Column(Modifier.fillMaxWidth().then(if (!compact) dragMod else Modifier)) {
            Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(width = 40.dp, height = 4.dp).clip(RoundedCornerShape(50)).background(pal.tint.copy(alpha = if (canCompact) .28f else .12f)))
            }
            if (showFull) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt("Útvonaltervező", Modifier.weight(1f), size = 16f, weight = 700, display = true)
                if (canCompact) IconBtn("chevron-down", "Összecsukás", { focus.clearFocus()
                    scope.launch { dragging = true; offset.animateTo(span(), spring(dampingRatio = .9f, stiffness = 500f)); onCompact(true); offset.snapTo(0f); dragging = false } }, size = 36.dp, iconSize = 18.dp)
                IconBtn("x", "Bezárás", onClose, size = 36.dp, iconSize = 18.dp)
            }
        }
        if (!showFull) {
            CompactPlan(plan, onExpand = { onCompact(false) }, onClose = onClose, onStart = onStart)
        } else {
        // ── Keresés ──
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                PillInput(query, { query = it }, when { assign != null -> "${assign!!.label}: cím, hely, link…"; plan.stops.isEmpty() -> "Hova mész? Cím, hely, link…"; else -> "Újabb megálló…" },
                    Modifier.focusRequester(fr), max = 400, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    onDone = { linkHit?.let { add(coordName(it), LatLng(it.lat, it.lng)) } ?: hits.firstOrNull()?.let { add(it.title, LatLng(it.lat, it.lng)) } })
            }
            Box(Modifier.size(44.dp).glass(22.dp).clip(CircleShape).press(onClick = { focus.clearFocus(); onPickOnMap() }), contentAlignment = Alignment.Center) {
                LIcon("crosshair", size = 18.dp) }
        }
        ScrollList(Modifier.weight(1f, fill = false).padding(horizontal = 12.dp)) {
            // ── Mentés mód (Otthon / Munkahely / kedvenc): a jelenlegi helyzet is választható ──
            assign?.let { k ->
                Row(Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(12.dp)).background(pal.primary.copy(alpha = .12f)).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LIcon(k.icon, size = 16.dp, tint = pal.primary)
                    Txt("${k.label} mentése: válassz helyet", Modifier.weight(1f), size = 12.5f, weight = 600)
                    TextBtn("Mégse", { assign = null }, variant = Variant.Ghost, small = true)
                }
                me.point?.let { p -> HitRow("locate-fixed", "Jelenlegi helyzetem", null, pal.primary) { add("Jelenlegi helyzet", p) } }
            }
            val q = query.trim().lowercase()
            if (q.isNotEmpty()) {
                val favHits = favs.filter { it.name.lowercase().contains(q) || it.kind.label.lowercase().contains(q) }.take(4)
                val visitHits = rankVisits(visits, System.currentTimeMillis()).filter { v -> v.name.lowercase().contains(q) && favHits.none { distanceMeters(it.pos, v.pos) < SAME_PLACE_M } }.take(4)
                val localPlaces = places.filter { it.name.lowercase().contains(q) && it.spots.isNotEmpty() }.take(3)
                val localPeople = people.filter { it.name.lowercase().contains(q) }.take(3)
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    linkHit?.let { h -> HitRow("map-pin", coordName(h), if (h.name != null) String.format(Locale.US, "%.5f, %.5f", h.lat, h.lng) else "Koordináta / térképlink", pal.primary) { add(coordName(h), LatLng(h.lat, h.lng)) } }
                    favHits.forEach { f -> HitRow(f.kind.icon, f.name, f.kind.label, pal.primary) { add(f.name, f.pos) } }
                    visitHits.forEach { v -> HitRow("history", v.name, "Korábbi úticél · ${v.count}×", pal.mutedForeground, onRemove = { nav.removeVisit(v) }) { add(v.name, v.pos) } }
                    localPeople.forEach { p -> HitRow("user-round", p.name, "Szobatárs – a mostani helye", parseColor(p.color)) { add(p.name, p.at) } }
                    localPlaces.forEach { pl -> HitRow("map-pin", pl.name, "Saját hely", pal.primary) { val s = pl.spots.first(); add(pl.name, LatLng(s.lat, s.lng)) } }
                    hits.forEach { h -> HitRow("map-pin", h.title, h.subtitle, pal.mutedForeground) { add(h.title, LatLng(h.lat, h.lng)) } }
                    when {
                        searching -> Txt("Keresés…", size = 12f, color = pal.mutedForeground, modifier = Modifier.padding(8.dp))
                        searchErr != null -> Txt(searchErr!!, size = 12f, color = pal.destructive, modifier = Modifier.padding(8.dp))
                        q.length >= 3 && linkHit == null && hits.isEmpty() && favHits.isEmpty() && visitHits.isEmpty() && localPlaces.isEmpty() && localPeople.isEmpty() ->
                            Txt("Nincs találat.", size = 12f, color = pal.mutedForeground, modifier = Modifier.padding(8.dp))
                    }
                }
            } else {
                // ── Gyors választás: Otthon, Munkahely, autó (parkoló), „itt parkolok” ──
                QuickChips(favs, onGo = { f -> add(f.name, f.pos) }, onAssign = { k -> assign = k; runCatching { fr.requestFocus() } },
                    onPark = { if (nav.parkHere()) g.toast("success", "Parkoló mentve") else g.toast("warning", "Még nincs helyzet") })
                if (plan.stops.isEmpty() && assign == null) Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // Gyakori, még nem mentett hely: felajánljuk mentésre
                    frequentCandidate(visits, favs)?.let { v -> FrequentCard(v, onSave = { k -> nav.saveFavorite(k, if (k == FavKind.STAR) v.name else k.label, v.pos); nav.markOffered(v) },
                        onDismiss = { nav.markOffered(v) }) }
                    favs.filter { it.kind == FavKind.STAR }.take(5).forEach { f -> HitRow("star", f.name, "Kedvenc", pal.primary) { add(f.name, f.pos) } }
                    val recent = rankVisits(visits, System.currentTimeMillis()).filter { v -> favs.none { distanceMeters(it.pos, v.pos) < SAME_PLACE_M } }.take(6)
                    if (recent.isNotEmpty()) Txt("Korábbi úticélok", size = 12f, weight = 600, color = pal.mutedForeground, modifier = Modifier.padding(start = 8.dp, top = 6.dp))
                    recent.forEach { v -> HitRow("history", v.name, "${v.count}× · ${java.text.SimpleDateFormat("MMM d.", Locale("hu")).format(Date(v.lastAt))}", pal.mutedForeground,
                        onRemove = { nav.removeVisit(v) }) { add(v.name, v.pos) } }
                    people.take(4).forEach { p -> HitRow("user-round", p.name, "Szobatárs – a mostani helye", parseColor(p.color)) { add(p.name, p.at) } }
                    places.filter { it.spots.isNotEmpty() }.take(4).forEach { pl -> HitRow("map-pin", pl.name, "Saját hely", pal.primary) { val s = pl.spots.first(); add(pl.name, LatLng(s.lat, s.lng)) } }
                }
            }
            // ── Megállók ──
            if (plan.stops.isNotEmpty() && q.isEmpty()) {
                Column(Modifier.fillMaxWidth().glassInset(16.dp).padding(vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        LIcon("locate-fixed", size = 16.dp, tint = pal.primary); Txt("Saját helyzet", size = 13f, color = pal.mutedForeground)
                    }
                    StopList(plan.stops, favs, onMove = nav::moveStop, onRemove = nav::removeStop, onStar = { w ->
                        val f = favs.firstOrNull { distanceMeters(it.pos, w.at) < SAME_PLACE_M }
                        if (f != null) nav.removeFavorite(f.id) else { nav.saveFavorite(FavKind.STAR, w.name, w.at); g.toast("success", "Kedvencekhez adva: ${w.name}") }
                    })
                }
                Spacer(Modifier.height(10.dp))
                // ── Jármű és beállítások ──
                Segmented(Vehicle.entries, vehicle, { it.label }, { v -> nav.setVehicle(v) })
                Spacer(Modifier.height(8.dp))
                Txt("Bemondás", size = 12f, weight = 600, color = pal.mutedForeground, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
                VoiceModePicker(VoiceMode.of(prefs.voiceMode)) { m -> g.updatePrefs { it.copy(voiceMode = m.key) } }
                Spacer(Modifier.height(8.dp))
                if (vehicle == Vehicle.CAR || vehicle == Vehicle.TRUCK) Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt("Fizetős utak kerülése", Modifier.weight(1f), size = 13f)
                    PPSwitch(prefs.avoidTolls, { on -> g.updatePrefs { it.copy(avoidTolls = on) }; nav.replan() })
                }
                if (vehicle == Vehicle.TRUCK) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).press { truckOpen = !truckOpen }.padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Txt("Teherautó: ${truckSummary(prefs.truck)}", Modifier.weight(1f), size = 13f)
                        LIcon(if (truckOpen) "chevron-up" else "chevron-down", size = 16.dp, tint = pal.mutedForeground)
                    }
                    Expansion(truckOpen) { TruckEditor(prefs.truck) { t -> g.updatePrefs { it.copy(truck = t) } }
                        TextBtn("Újratervezés ezekkel", { truckOpen = false; nav.replan() }, Modifier.fillMaxWidth().padding(top = 6.dp), variant = Variant.Outline, small = true) }
                }
                Spacer(Modifier.height(8.dp))
                // ── Változatok ──
                when {
                    plan.busy -> Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.Center) { Txt("Útvonal tervezése…", size = 13f, color = pal.mutedForeground) }
                    plan.error != null -> Txt(plan.error!!, size = 13f, color = pal.destructive, modifier = Modifier.padding(8.dp))
                    else -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val best = plan.routes.minOfOrNull { it.timeS } ?: 0.0
                        plan.routes.forEachIndexed { i, r -> RouteCard(r, i, i == plan.selected, best, plan.routes.any { it.engine == "Betanított" }) { nav.selectRoute(i) } }
                        plan.note?.let { Txt(it, size = 11.5f, color = pal.warn, modifier = Modifier.padding(start = 4.dp), lineHeight = 15f) }
                        TrafficInfo(plan.traffic, plan.trafficNote)
                        if (plan.routes.size == 1 && plan.stops.size == 1) Txt("Nincs más útvonal", size = 11f, color = pal.mutedForeground, modifier = Modifier.padding(start = 4.dp))
                        if (plan.stops.size > 1) Txt("Húzással átrendezheted", size = 11f, color = pal.mutedForeground, modifier = Modifier.padding(start = 4.dp), lineHeight = 15f)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
        // ── Indítás ──
        if (plan.stops.isNotEmpty() && query.isEmpty()) Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextBtn("Törlés", { nav.clearPlan() }, variant = Variant.Outline)
            PPButton({ onStart() }, Modifier.weight(1f), enabled = plan.routes.isNotEmpty() && !plan.busy, height = 44.dp) { c ->
                LIcon("navigation", size = 18.dp, tint = c); Spacer(Modifier.width(8.dp)); BtnText("Indítás", c) }
        } else Spacer(Modifier.height(8.dp))
        }
    }
}

/** Otthon, Munkahely (ha nincs mentve: koppintásra megadható), az autó (parkoló) és „Itt parkolok”. */
@Composable
private fun QuickChips(favs: List<Favorite>, onGo: (Favorite) -> Unit, onAssign: (FavKind) -> Unit, onPark: () -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (k in listOf(FavKind.HOME, FavKind.WORK)) {
            val f = favs.firstOrNull { it.kind == k }
            Chip(k.icon, k.label, set = f != null) { if (f != null) onGo(f) else onAssign(k) }
        }
        favs.firstOrNull { it.kind == FavKind.PARKING }?.let { f -> Chip("car", "Vissza az autóhoz", set = true) { onGo(f) } }
        Chip("map-pin", "Itt parkolok", set = false, onClick = onPark)
        Chip("star", "Kedvenc mentése", set = false) { onAssign(FavKind.STAR) }
    }
}

/** Kapcsolható chip ikonnal (útvonal-beállítások). */
@Composable
private fun Chip(icon: String, label: String, set: Boolean, onClick: () -> Unit) =
    Row(Modifier.clip(RoundedCornerShape(50)).background(if (set) pal.primary.copy(alpha = .16f) else pal.tint.copy(alpha = .07f))
        .then(if (set) Modifier.border(1.dp, pal.primary.copy(alpha = .5f), RoundedCornerShape(50)) else Modifier)
        .press(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LIcon(icon, size = 15.dp, tint = if (set) pal.primary else pal.foreground)
        Txt(if (set || label != "Otthon" && label != "Munkahely") label else "$label +", size = 13f, weight = 600, maxLines = 1)
    }

/** Gyakran felkeresett, még nem mentett hely: mentés Otthonnak / Munkahelynek / kedvencnek, vagy elvetés. */
@Composable
private fun FrequentCard(v: Visit, onSave: (FavKind) -> Unit, onDismiss: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).glassInset(16.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Txt("Gyakran mész ide", size = 12f, color = pal.mutedForeground)
                Txt("${v.name} · ${v.count}×", size = 14f, weight = 600, maxLines = 1)
            }
            IconBtn("x", "Nem kérem", onDismiss, size = 32.dp, iconSize = 14.dp, tint = pal.mutedForeground)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextBtn("Otthon", { onSave(FavKind.HOME) }, variant = Variant.Outline, small = true, icon = "house")
            TextBtn("Munkahely", { onSave(FavKind.WORK) }, variant = Variant.Outline, small = true, icon = "briefcase")
            TextBtn("Kedvenc", { onSave(FavKind.STAR) }, variant = Variant.Outline, small = true, icon = "star")
        }
    }
}

/** Kompakt nézet: a kiválasztott útvonal összefoglalója és az indítás – a térkép szinte teljesen látszik. */
@Composable
private fun CompactPlan(plan: hu.ourplace.app.location.PlanState, onExpand: () -> Unit, onClose: () -> Unit, onStart: () -> Unit) {
    val r = plan.routes.getOrNull(plan.selected)
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IconBtn("x", "Bezárás", onClose, size = 40.dp, iconSize = 18.dp, tint = pal.mutedForeground)
        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).press(onClick = onExpand).padding(vertical = 2.dp)) {
            when {
                plan.busy -> Txt("Útvonal tervezése…", size = 14f, color = pal.mutedForeground)
                r == null -> Txt(plan.error ?: "Nincs útvonal", size = 13f, color = pal.destructive, maxLines = 2)
                else -> {
                    Txt(fmtDuration(r.timeS), size = 17f, weight = 700, mono = true, color = pal.primary, maxLines = 1)
                    Txt("${fmtDist(r.lengthM)} · érk. ${clock(System.currentTimeMillis() + (r.timeS * 1000).toLong())}" +
                        (plan.stops.lastOrNull()?.let { " · ${it.name}" } ?: ""), size = 12f, color = pal.mutedForeground, maxLines = 1)
                }
            }
        }
        PPButton({ onStart() }, enabled = r != null && !plan.busy, height = 44.dp) { c ->
            LIcon("navigation", size = 18.dp, tint = c); Spacer(Modifier.width(8.dp)); BtnText("Indítás", c) }
    }
}

/** Találati sor. [onRemove]: törölhető (előzmény) – a végén X, és hosszú nyomásra is törlődik. */
@Composable
private fun HitRow(icon: String, title: String, subtitle: String?, tint: androidx.compose.ui.graphics.Color, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val g = (LocalContext.current.applicationContext as hu.ourplace.app.OurPlaceApp).graph
    /** Az előzmény törlése (rezgéssel, visszajelzéssel). */
    fun remove() { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); onRemove?.invoke(); g.toast("success", "„$title” törölve az előzményekből") }
    val tap = if (onRemove == null) Modifier.press(onClick = onClick)
        else Modifier.pointerInput(title) { detectTapGestures(onTap = { onClick() }, onLongPress = { remove() }) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).then(tap).padding(start = 8.dp, end = if (onRemove != null) 0.dp else 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(tint.copy(alpha = .16f)), contentAlignment = Alignment.Center) { LIcon(icon, size = 15.dp, tint = tint) }
        Column(Modifier.weight(1f)) {
            Txt(title, size = 14f, weight = 600, maxLines = 1)
            subtitle?.let { Txt(it, size = 12f, color = pal.mutedForeground, maxLines = 1) }
        }
        if (onRemove != null) IconBtn("x", "Törlés az előzményekből", { remove() }, size = 32.dp, iconSize = 14.dp, tint = pal.mutedForeground)
    }
}

// ───────── Megállók (húzással átrendezhető lista) ─────────
@Composable
private fun StopList(stops: List<Waypoint>, favs: List<Favorite>, onMove: (Int, Int) -> Unit, onRemove: (String) -> Unit, onStar: (Waypoint) -> Unit) {
    val rowPx = with(LocalDensity.current) { 44.dp.toPx() }
    var dragId by remember { mutableStateOf<String?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val stopsNow by rememberUpdatedState(stops)
    stops.forEachIndexed { i, s ->
        key(s.id) {
            val dragging = dragId == s.id
            Row(Modifier.fillMaxWidth().height(44.dp).zIndex(if (dragging) 1f else 0f)
                .offset { IntOffset(0, if (dragging) dragY.roundToInt() else 0) }
                .then(if (dragging) Modifier.shadow(10.dp, RoundedCornerShape(12.dp)).clip(RoundedCornerShape(12.dp)).background(pal.glassStrong) else Modifier)
                .padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val last = i == stops.lastIndex
                Box(Modifier.size(20.dp).clip(CircleShape).background(if (last) pal.primary else pal.tint.copy(alpha = .14f)), contentAlignment = Alignment.Center) {
                    if (last) LIcon("flag", size = 11.dp, tint = pal.primaryForeground) else Txt("${i + 1}", size = 11f, weight = 700, mono = true)
                }
                Txt(s.name, Modifier.weight(1f), size = 14f, weight = 600, maxLines = 1)
                val starred = favs.any { distanceMeters(it.pos, s.at) < SAME_PLACE_M }
                IconBtn("star", if (starred) "Kedvenc törlése" else "Kedvencekhez", { onStar(s) }, size = 36.dp, iconSize = 16.dp, tint = if (starred) pal.warn else pal.mutedForeground)
                // Fogantyú: húzásra a sor követi az ujjat, félsor elmozdulásnál helyet cserél a szomszédjával
                if (stops.size > 1) Box(Modifier.size(36.dp).pointerInput(s.id) {
                    detectDragGestures(onDragStart = { dragId = s.id; dragY = 0f }, onDragEnd = { dragId = null; dragY = 0f }, onDragCancel = { dragId = null; dragY = 0f }) { ch, d ->
                        ch.consume(); dragY += d.y
                        val idx = stopsNow.indexOfFirst { it.id == s.id }
                        if (dragY > rowPx / 2 && idx < stopsNow.lastIndex) { onMove(idx, idx + 1); dragY -= rowPx }
                        else if (dragY < -rowPx / 2 && idx > 0) { onMove(idx, idx - 1); dragY += rowPx }
                    }
                }, contentAlignment = Alignment.Center) { LIcon("grip-vertical", size = 18.dp, tint = pal.mutedForeground) }
                IconBtn("x", "Megálló törlése", { onRemove(s.id) }, size = 36.dp, iconSize = 16.dp, tint = pal.mutedForeground)
            }
        }
    }
}

// ───────── Útvonal-változat ─────────
@Composable
private fun RouteCard(r: NavRoute, index: Int, selected: Boolean, bestS: Double, hasTrained: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(pal.tint.copy(alpha = .05f), shape).then(if (selected) Modifier.indicator(true, shape) else Modifier.border(1.dp, pal.glassEdge, shape))
        .press(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt(fmtDuration(r.timeS), size = 17f, weight = 700, mono = true, color = if (selected) pal.primary else pal.foreground)
                val diff = ((r.timeS - bestS) / 60).roundToInt()
                if (diff > 0) Txt("+$diff perc", size = 12f, color = pal.mutedForeground, mono = true)
            }
            Txt("${fmtDist(r.lengthM)} · érkezés ${clock(System.currentTimeMillis() + (r.timeS * 1000).toLong())}", size = 12f, color = pal.mutedForeground)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (index == 0) Tag("Javasolt", pal.primary)
            if (r.hasToll) Tag("Fizetős", pal.warn)
            if (r.hasHighway) Tag("Autópálya", pal.mutedForeground)
            if (r.engine == "Betanított") Tag("Betanított", TrainColor)
            else if (r.engine != "Valhalla") Tag(r.engine, pal.mutedForeground)
            else if (hasTrained) Tag("Tervező eredeti", pal.mutedForeground)
        }
    }
}

/** Kis színes címke (pl. „gyorsabb”, „fizetős”). */
@Composable
private fun Tag(text: String, c: androidx.compose.ui.graphics.Color) =
    Box(Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = .15f)).padding(horizontal = 8.dp, vertical = 2.dp)) { Txt(text, size = 10.5f, weight = 600, color = c) }

/** Időpont óra:perc. */
fun clock(ms: Long): String = SimpleDateFormat("HH:mm", Locale("hu")).format(Date(ms))

/** Szám magyar tizedesvesszővel. */
private fun dec(v: Double, digits: Int = 1) = String.format(Locale("hu"), "%.${digits}f", v).replace('.', ',')
/** A teherautó méretei röviden (magasság, tömeg, veszélyes áru). */
fun truckSummary(t: TruckSpec) = "${dec(t.height)} m · ${dec(t.weight, 0)} t" + if (t.hazmat) " · veszélyes áru" else ""

// ───────── Teherautó adatai ─────────
@Composable
fun TruckEditor(t: TruckSpec, onChange: (TruckSpec) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Stepper("Magasság", t.height, "m", 0.1, 2.0..5.0) { onChange(t.copy(height = it)) }
        Stepper("Szélesség", t.width, "m", 0.05, 1.8..3.0, 2) { onChange(t.copy(width = it)) }
        Stepper("Hosszúság", t.length, "m", 0.5, 5.0..25.0) { onChange(t.copy(length = it)) }
        Stepper("Össztömeg", t.weight, "t", 0.5, 3.5..60.0) { onChange(t.copy(weight = it)) }
        Stepper("Tengelyterhelés", t.axleLoad, "t", 0.5, 2.0..15.0) { onChange(t.copy(axleLoad = it)) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt("Veszélyes áru (ADR)", Modifier.weight(1f), size = 13f)
            PPSwitch(t.hazmat, { onChange(t.copy(hazmat = it)) })
        }
    }
}

/** Léptető (− érték +) egységgel és határokkal. */
@Composable
private fun Stepper(label: String, v: Double, unit: String, step: Double, range: ClosedFloatingPointRange<Double>, digits: Int = 1, onChange: (Double) -> Unit) =
    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Txt(label, Modifier.weight(1f), size = 13f)
        IconBtn("minus", "Kevesebb", { onChange(((v - step).coerceIn(range.start, range.endInclusive) * 100).roundToInt() / 100.0) }, size = 34.dp)
        Txt("${dec(v, digits)} $unit", Modifier.widthIn(min = 72.dp), size = 13f, weight = 600, mono = true, align = androidx.compose.ui.text.style.TextAlign.Center)
        IconBtn("plus", "Több", { onChange(((v + step).coerceIn(range.start, range.endInclusive) * 100).roundToInt() / 100.0) }, size = 34.dp)
    }

// ───────── Navigáció: a következő manőver (fent) ─────────
@Composable
fun NavBanner(a: ActiveNav, modifier: Modifier = Modifier) {
    val pr = a.progress
    val m = pr?.next?.let { a.route.maneuvers.getOrNull(it) }
    val key = when { a.arrived -> "arrived"; a.rerouting -> "reroute"; a.offRoute -> "off"; else -> "m${pr?.next}" }
    val shape = RoundedCornerShape(22.dp)
    AnimatedContent(key, modifier, transitionSpec = {
        (slideInVertically(tween(260)) { -it / 2 } + fadeIn(tween(200))) togetherWith fadeOut(tween(120))
    }, label = "navb") { k ->
        Row(Modifier.fillMaxWidth().shadow(18.dp, shape, ambientColor = pal.shade.copy(.7f), spotColor = pal.shade.copy(.7f)).clip(shape).background(pal.glassStrong, shape)
            .topHighlight(.10f).border(1.dp, pal.glassEdge, shape).padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val icon = when (k) { "arrived" -> "flag"; "reroute" -> "route"; "off" -> "route"; else -> m?.let { maneuverIcon(it.type) } ?: "arrow-up" }
            Box(Modifier.size(54.dp).clip(RoundedCornerShape(16.dp)).background(if (k == "off" && a.training) TrainColor else if (k == "off") pal.warn else pal.primary), contentAlignment = Alignment.Center) {
                // Körforgalom: a kijárat száma ránézésre, a jel közepén
                if (k.startsWith("m") && m?.type == 26 && m.exitCount > 0) RoundaboutGlyph(m.exitCount, 40.dp, pal.primaryForeground)
                else LIcon(icon, size = 30.dp, tint = pal.primaryForeground) }
            Column(Modifier.weight(1f)) {
                when (k) {
                    "arrived" -> { Txt("Megérkeztél", size = 20f, weight = 700, display = true); a.legStops.lastOrNull()?.let { st ->
                        val side = when (hu.ourplace.app.domain.arrivalSide(a.route, st.at)) { 1 -> " · jobb oldalon"; -1 -> " · bal oldalon"; else -> "" }
                        Txt(st.name + side, size = 13f, color = pal.mutedForeground, maxLines = 1) } }
                    "reroute" -> Txt("Újratervezés…", size = 18f, weight = 700, display = true)
                    "off" -> Txt(if (a.training) "Betanítás: saját út" else "Letértél az útvonalról", size = 16f, weight = 700)
                    else -> {
                        Txt(if (pr != null) fmtDist(pr.distToNext) else "…", size = 24f, weight = 700, mono = true, lineHeight = 28f)
                        val (main, sub) = m?.let { bannerText(it, pr?.next?.let { i -> a.route.maneuvers.getOrNull(i - 1) }) } ?: ("Kövesd az útvonalat" to null)
                        Txt(main, size = 16f, weight = 700, maxLines = 1, lineHeight = 20f)
                        sub?.let { Txt(it, size = 12f, color = pal.mutedForeground, maxLines = 1, lineHeight = 16f) }
                    }
                }
            }
        }
    }
}

/** Körforgalom-jel: gyűrű, benne a kijárat száma nagyban, jól olvashatóan. */
@Composable
fun RoundaboutGlyph(exit: Int, size: androidx.compose.ui.unit.Dp, color: androidx.compose.ui.graphics.Color) =
    Box(Modifier.size(size).border(size * 0.09f, color, CircleShape), contentAlignment = Alignment.Center) {
        Txt("$exit", size = size.value * 0.5f, weight = 800, color = color, mono = true, lineHeight = size.value * 0.56f)
    }

// ───────── Navigáció: érkezés és vezérlők (lent) ─────────
@Composable
fun NavBar(a: ActiveNav, voice: Boolean, onVoice: () -> Unit, mode: VoiceMode, onMode: () -> Unit, onOverview: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier,
           expanded: Boolean = false, onStepsTouch: () -> Unit = {}, stepsMaxHeight: androidx.compose.ui.unit.Dp = 320.dp, frosted: Boolean = false,
           onCollapse: () -> Unit = {}, onOpenChange: (Boolean) -> Unit = {},
           backdrop: androidx.compose.ui.graphics.ImageBitmap? = null, backdropOffset: androidx.compose.ui.geometry.Offset = androidx.compose.ui.geometry.Offset.Zero) {
    val pr = a.progress
    val remS = pr?.remainingS ?: a.route.timeS; val remM = pr?.remainingM ?: a.route.lengthM
    // Kinyitva maga a sáv nő felfelé (legfeljebb a képernyő feléig); ilyenkor átlátszatlan, hogy a térkép feliratai ne keveredjenek a lépésekkel
    val shape = RoundedCornerShape(28.dp)
    // Kinyitva homályos üveg: mögötte a térkép elmosott képe (frosted), erre egy félig áttetsző réteg – így olvasható, de nem tömör
    // A lista ugyanazzal az animációval csukódik vissza, amivel kinyílt; a homályos háttér a csukás végéig marad
    val vis = remember { MutableTransitionState(false) }
    vis.targetState = expanded
    val open = vis.currentState || vis.targetState
    LaunchedEffect(open) { onOpenChange(open) }
    // A panel teteje (fogantyú) lefelé húzható: húzás közben a lista követi az ujjat, elég messze engedve becsukódik
    var drag by remember { mutableStateOf(0f) }
    LaunchedEffect(expanded) { if (expanded) drag = 0f }
    val density = LocalDensity.current
    Box(modifier.then(if (open) Modifier.shadow(18.dp, shape).clip(shape) else Modifier)) {
    // Homályos háttér: a térkép pillanatképe pontosan a panel alatt lévő része, elmosva (Android 12+), a panel alakjára vágva
    if (open && frosted && backdrop != null && android.os.Build.VERSION.SDK_INT >= 31) Box(Modifier.matchParentSize().graphicsLayer {
        renderEffect = androidx.compose.ui.graphics.BlurEffect(18.dp.toPx(), 18.dp.toPx(), androidx.compose.ui.graphics.TileMode.Clamp); clip = true; this.shape = shape
    }.drawBehind { drawImage(backdrop, topLeft = androidx.compose.ui.geometry.Offset(-backdropOffset.x, -backdropOffset.y)) })
    Column(Modifier.then(if (open) Modifier.background(pal.glassStrong.copy(alpha = if (frosted) .62f else .9f), shape)
        .border(1.dp, pal.glassEdge, shape) else Modifier.glass(shape = shape))) {
    AnimatedVisibility(vis, enter = expandVertically(tween(280), expandFrom = Alignment.Bottom) + fadeIn(tween(200)),
        exit = shrinkVertically(tween(280), shrinkTowards = Alignment.Bottom) + fadeOut(tween(200))) {
        Column(Modifier.pointerInput(Unit) {
            detectVerticalDragGestures(onDragEnd = { if (drag > 70 * density.density) onCollapse() else drag = 0f }, onDragCancel = { drag = 0f }) { ch, dy ->
                ch.consume(); drag = (drag + dy).coerceAtLeast(0f); onStepsTouch()
            }
        }) {
            Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.width(40.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(pal.mutedForeground.copy(alpha = .5f))) }
            RouteStepsList(a, onStepsTouch, (stepsMaxHeight - with(density) { drag.toDp() }).coerceAtLeast(40.dp))
        }
    }
    Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        // Érkezés, hátralévő idő és táv: tömör alakban, hogy mindig kiférjen („1 ó 8 p · 98 km”)
        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).press(onClick = onOverview)) {
            Txt(clock(System.currentTimeMillis() + (remS * 1000).toLong()), size = 18f, weight = 700, mono = true, color = pal.primary, lineHeight = 22f, maxLines = 1)
            Txt("${fmtDurationShort(remS)} · ${fmtDist(remM)}" + if (a.legStops.size > 1) " · ${a.legStops.size - 1} megálló" else "", size = 12f, color = pal.mutedForeground, maxLines = 1)
        }
        // Bemondási mód: kompakt, fix szélességű gomb (INFO / NORM / NAVI) – egy koppintással vált
        Box(Modifier.width(48.dp).height(32.dp).clip(RoundedCornerShape(16.dp)).background(pal.primary.copy(alpha = .16f)).press(onClick = onMode),
            contentAlignment = Alignment.Center) { Txt(modeShort(mode), size = 10.5f, weight = 700, color = pal.primary, mono = true, maxLines = 1) }
        IconBtn(if (voice) "volume-2" else "volume-x", "Hang", onVoice, size = 40.dp, iconSize = 19.dp, tint = if (voice) pal.foreground else pal.mutedForeground)
        IconBtn("x", "Navigáció leállítása", onStop, size = 40.dp, iconSize = 19.dp, tint = pal.destructive)
    }
    }
    }
}

/**
 * A teljes hátralévő útvonal lépésenként (a navigációs sáv felfelé nyíló része): merre, hány km múlva, körforgalomban
 * hányadik kijárat, és mikor érsz oda. [onTouch]: görgetés – a hívó újraindítja az automatikus becsukást.
 */
@Composable
fun RouteStepsList(a: ActiveNav, onTouch: () -> Unit, maxHeight: androidx.compose.ui.unit.Dp) {
    val r = a.route
    val along = a.progress?.snap?.along ?: 0.0
    val first = a.progress?.next ?: 1
    val now = System.currentTimeMillis()
    // Indulás és a körforgalom elhagyása (27) nem külön lépés: a körforgalom sora már mondja, hányadik kijáraton
    val steps = (first until r.maneuvers.size).map { i -> i to r.maneuvers[i] }.filter { (_, m) -> m.type !in setOf(1, 2, 3, 27) }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(list.isScrollInProgress) { if (list.isScrollInProgress) onTouch() }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            Txt("Útvonal lépésenként", size = 15f, weight = 700)
            Txt("${fmtDist(a.progress?.remainingM ?: r.lengthM)} · ${fmtDuration(a.progress?.remainingS ?: r.timeS)}", size = 12f, color = pal.mutedForeground)
        }
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = maxHeight), state = list,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
            items(steps.size) { k ->
                val (i, m) = steps[k]
                val dist = (r.mStart[i] - along).coerceAtLeast(0.0)
                val tS = (first until i).sumOf { r.maneuvers[it].timeS }.coerceAtLeast(0.0)
                val (main, sub) = bannerText(m, r.maneuvers.getOrNull(i - 1))
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(pal.primary.copy(alpha = .14f)), contentAlignment = Alignment.Center) {
                        if (m.type == 26 && m.exitCount > 0) RoundaboutGlyph(m.exitCount, 26.dp, pal.primary) else LIcon(maneuverIcon(m.type), size = 17.dp, tint = pal.primary) }
                    Column(Modifier.weight(1f)) {
                        Txt("${fmtDist(dist)} · $main", size = 13f, weight = 600, lineHeight = 17f, maxLines = 2)
                        Txt(listOfNotNull(sub, clock(now + (tS * 1000).toLong())).joinToString(" · "), size = 11f, color = pal.mutedForeground, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** A hangmód rövid neve a chipen. */
fun modeShort(m: VoiceMode) = when (m) { VoiceMode.INFO -> "INFO"; VoiceMode.NORMAL -> "NORM"; VoiceMode.NAV -> "NAVI" }

/** Tömör időtartam a navigációs sávhoz: „45 perc”, „1 ó 8 p”. */
fun fmtDurationShort(s: Double): String { val min = Math.round(s / 60).toInt(); return if (min < 60) "$min perc" else "${min / 60} ó ${min % 60} p" }

/** A bemondási mód választója (tervező, beállítások): Informatív / Normál / Navigáció. */
@Composable
fun VoiceModePicker(mode: VoiceMode, onPick: (VoiceMode) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Segmented(VoiceMode.entries, mode, { it.label }, onPick)
        Txt(when (mode) {
            VoiceMode.INFO -> "Utca, útszám, kijárat, település"
            VoiceMode.NORMAL -> "Útnév egyszer, utána irány és táv"
            VoiceMode.NAV -> "Csak irány: 3 km, 1 km, ott"
        }, size = 11f, color = pal.mutedForeground, modifier = Modifier.padding(start = 4.dp))
    }
}

// ───────── Beállítások: Navigáció ─────────
@Composable
fun NavSettingsPanel(onBack: () -> Unit) {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val prefs by g.prefs.collectAsState()
    BackHeader("Navigáció", onBack)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = dlgMax(560.dp, 100.dp)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Txt("Hangos bemondás", size = 14f, weight = 600)
                    Txt("Magyar felolvasóhang kell", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                }
                PPSwitch(prefs.navVoice, { on -> g.updatePrefs { it.copy(navVoice = on) } })
            }
            Row(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Txt("Félbehagyott navigáció folytatása", size = 14f, weight = 600)
                    Txt("Újraindításkor kérdés nélkül", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                }
                PPSwitch(prefs.resumeNav, { on -> g.updatePrefs { it.copy(resumeNav = on) } })
            }
            Row(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Txt("Zárképernyő felett is", size = 14f, weight = 600)
                    Txt("Navigáción kívül is, feloldás nélkül",
                        size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                }
                PPSwitch(prefs.overLock, { on -> g.updatePrefs { it.copy(overLock = on) } })
            }
            Row(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Txt("Képernyő felkapcsolása manővernél", size = 14f, weight = 600)
                    Txt("Kanyar előtt pár másodpercre",
                        size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                }
                PPSwitch(prefs.wakeOnTurn, { on -> g.updatePrefs { it.copy(wakeOnTurn = on) } })
            }
            TrafficSettings(prefs) { f -> g.updatePrefs(f) }
            SatelliteSettings(prefs) { f -> g.updatePrefs(f) }
            Txt("Bemondási mód", size = 13f, weight = 600, modifier = Modifier.padding(start = 4.dp))
            VoiceModePicker(VoiceMode.of(prefs.voiceMode)) { m -> g.updatePrefs { it.copy(voiceMode = m.key) } }
            Txt("Alapértelmezett jármű", size = 13f, weight = 600, modifier = Modifier.padding(start = 4.dp))
            Segmented(Vehicle.entries, Vehicle.of(prefs.vehicle), { it.label }, { v -> g.updatePrefs { it.copy(vehicle = v.key) } })
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt("Fizetős utak kerülése", Modifier.weight(1f), size = 13f)
                PPSwitch(prefs.avoidTolls, { on -> g.updatePrefs { it.copy(avoidTolls = on) } })
            }
            Column(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp)) {
                Txt("Teherautó adatai", size = 14f, weight = 600)
                Txt("A korlátozások elkerüléséhez", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                TruckEditor(prefs.truck) { t -> g.updatePrefs { it.copy(truck = t) } }
            }
            Txt("Valhalla (FOSSGIS), Photon (komoot), Nominatim, Overpass – © OpenStreetMap. GeoNames (CC BY 4.0). Tervezéskor a megállók és a helyzeted ezekhez kerül.",
                size = 11f, color = pal.mutedForeground, lineHeight = 15f)
        }
    }
}

// ───────── Beállítások: Térkép forrás ─────────
@Composable
fun MapSourcePanel(onBack: () -> Unit) {
    val ctx = LocalContext.current
    BackHeader("Térkép forrás", onBack)
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("OpenFreeMap" to "https://openfreemap.org", "© OpenMapTiles" to "https://www.openmaptiles.org/", "© OpenStreetMap közreműködők" to "https://www.openstreetmap.org/copyright")
            .forEach { (label, url) ->
                PPButton({ runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }, Modifier.fillMaxWidth(), variant = Variant.Outline) { c ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        BtnText(label, c); LIcon("external-link", size = 16.dp, tint = c) }
                }
            }
    }
}

// ───────── Beállítások: Kedvenc helyek és előzmények ─────────
@Composable
fun FavoritesPanel(onBack: () -> Unit) {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val favs by g.navigator.favorites.collectAsState(); val visits by g.navigator.visits.collectAsState()
    BackHeader("Kedvenc helyek", onBack)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = dlgMax(560.dp, 100.dp)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (favs.isEmpty()) Txt("Még nincs mentett hely",
                size = 12f, color = pal.mutedForeground, lineHeight = 16f)
            favs.sortedBy { it.kind.ordinal }.forEach { f ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(30.dp).clip(CircleShape).background(pal.primary.copy(alpha = .16f)), contentAlignment = Alignment.Center) { LIcon(f.kind.icon, size = 15.dp, tint = pal.primary) }
                    Column(Modifier.weight(1f)) { Txt(f.name, size = 14f, weight = 600, maxLines = 1); Txt(f.kind.label, size = 12f, color = pal.mutedForeground) }
                    IconBtn("trash-2", "Törlés", { g.navigator.removeFavorite(f.id) }, size = 36.dp, tint = pal.mutedForeground)
                }
            }
            if (visits.isNotEmpty()) {
                Divider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Txt("Korábbi úticélok (${visits.size})", Modifier.weight(1f), size = 13f, weight = 600)
                    TextBtn("Mind törlése", { g.navigator.clearVisits() }, variant = Variant.Ghost, small = true)
                }
                rankVisits(visits, System.currentTimeMillis()).forEach { v ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Txt("${v.name} · ${v.count}×", Modifier.weight(1f), size = 13f, maxLines = 1)
                        IconBtn("x", "Törlés", { g.navigator.removeVisit(v) }, size = 32.dp, iconSize = 14.dp, tint = pal.mutedForeground)
                    }
                }
            }
        }
    }
}

// ───────── Forgalmi infó ─────────
/** A kiválasztott útvonal forgalma a tervezőben: összegzés, és eseményenként egy sor (honnan, mi, késés). */
@Composable
private fun TrafficInfo(list: List<RouteIncident>?, note: String?) {
    if (list == null && note == null) return
    Column(Modifier.fillMaxWidth().padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (list != null) {
            Txt(trafficLine(list), size = 12.5f, weight = 600, color = if (list.any { it.ev.kind.severe }) pal.warn else pal.mutedForeground)
            list.take(5).forEach { ri -> Txt(incidentCue(ri, ri.from.coerceAtLeast(50.0)), size = 11.5f, color = pal.mutedForeground, maxLines = 1) }
        }
        note?.let { Txt(it, size = 11f, color = pal.mutedForeground, maxLines = 1) }
    }
}

/** Beállítás: a műholdkép forrásai – saját Google- és MapTiler-kulcs (üres: a buildbe tett kulcs; MapTiler híján az Esri tartalék). */
@Composable
private fun SatelliteSettings(prefs: hu.ourplace.app.data.Prefs, update: ((hu.ourplace.app.data.Prefs) -> hu.ourplace.app.data.Prefs) -> Unit) {
    val built = hu.ourplace.app.BuildConfig.MAPTILER_KEY.isNotBlank()
    var open by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf(prefs.maptilerKey) }
    val gBuilt = hu.ourplace.app.BuildConfig.GOOGLE_KEY.isNotBlank()
    var gKey by remember { mutableStateOf(prefs.googleKey) }
    Column(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).press { open = !open }) {
            Txt("Műholdkép", size = 14f, weight = 600)
            Txt((if (prefs.googleKey.isNotBlank() || gBuilt) "Google · " else "") + when { prefs.maptilerKey.isNotBlank() -> "MapTiler (saját kulcs) · tartalék: Esri"; built -> "MapTiler · tartalék: Esri"; else -> "Esri (nincs MapTiler-kulcs)" },
                size = 12f, color = pal.mutedForeground, lineHeight = 16f)
        }
        Expansion(open) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PillInput(gKey, { gKey = it.trim() }, if (gBuilt) "Saját Google-kulcs (nem kötelező)" else "Google-kulcs (Map Tiles API)", max = 64, height = 40.dp,
                    onDone = { update { it.copy(googleKey = gKey) } })
                PillInput(key, { key = it.trim() }, if (built) "Saját MapTiler-kulcs (nem kötelező)" else "MapTiler-kulcs", max = 64, height = 40.dp,
                    onDone = { update { it.copy(maptilerKey = key) } })
                TextBtn("Mentés", { update { it.copy(maptilerKey = key, googleKey = gKey) }; open = false }, Modifier.fillMaxWidth(), variant = Variant.Outline, small = true)
            }
        }
    }
}

/** Beállítás: forgalmi infó be/ki, saját TomTom-kulcs, tartaléknak Útinform (NAP) letöltési cím, felhasználó, jelszó. */
@Composable
private fun TrafficSettings(prefs: hu.ourplace.app.data.Prefs, update: ((hu.ourplace.app.data.Prefs) -> hu.ourplace.app.data.Prefs) -> Unit) {
    val built = hu.ourplace.app.BuildConfig.TOMTOM_KEY.isNotBlank()
    val napOn = prefs.napUrl.isNotBlank() || hu.ourplace.app.BuildConfig.NAP_URL.isNotBlank()
    var open by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf(prefs.tomtomKey) }
    var url by remember { mutableStateOf(prefs.napUrl) }
    var user by remember { mutableStateOf(prefs.napUser) }
    var pass by remember { mutableStateOf(prefs.napPass) }
    Column(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).press { open = !open }) {
                Txt("Forgalmi infó", size = 14f, weight = 600)
                Txt(when { prefs.tomtomKey.isNotBlank() -> "TomTom (saját kulcs)"; built -> "TomTom"; napOn -> "Útinform"; else -> "Nincs kulcs" } +
                    if (napOn && (built || prefs.tomtomKey.isNotBlank())) " · tartalék: Útinform" else "",
                    size = 12f, color = pal.mutedForeground, lineHeight = 16f)
            }
            PPSwitch(prefs.traffic, { on -> update { it.copy(traffic = on) } })
        }
        Expansion(open) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PillInput(key, { key = it.trim() }, if (built) "Saját TomTom-kulcs (nem kötelező)" else "TomTom-kulcs", max = 64, height = 40.dp,
                    onDone = { update { it.copy(tomtomKey = key) } })
                PillInput(url, { url = it.trim() }, "Saját Útinform (NAP) cím (nem kötelező)", max = 300, height = 40.dp, onDone = { update { it.copy(napUrl = url) } })
                PillInput(user, { user = it }, "NAP felhasználó", max = 80, height = 40.dp, onDone = { update { it.copy(napUser = user) } })
                PillInput(pass, { pass = it }, "NAP jelszó", max = 80, height = 40.dp,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                    onDone = { update { it.copy(napPass = pass) } })
                TextBtn("Mentés", { update { it.copy(tomtomKey = key, napUrl = url, napUser = user, napPass = pass) }; open = false },
                    Modifier.fillMaxWidth(), variant = Variant.Outline, small = true)
            }
        }
    }
}
