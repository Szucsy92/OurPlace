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
//   • RoutePlannerSheet – a tervező lap (keresés, megállók, beállítások, változatok, indítás)
//   • StopRow – egy megálló (húzható)
//   • RouteCard – egy útvonal-változat
//   • TruckEditor – a teherautó adatai
//   • NavBanner – a következő manőver (fent)
//   • NavBar – érkezés, hang, leállítás (lent)
//   • NavSettingsPanel / MapSourcePanel – a Beállítások két nézete
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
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
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.data.PlaceHit
import hu.ourplace.app.data.searchPlaces
import hu.ourplace.app.domain.*
import hu.ourplace.app.location.ActiveNav
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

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
    val vehicle = Vehicle.of(prefs.vehicle)
    val shape = RoundedCornerShape(Radius2xl)
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.72f).dp

    // Üres tervezőnél azonnal a keresőmezőbe ugrunk (a billentyűzettel együtt felemelkedik a lap)
    LaunchedEffect(Unit) { if (plan.stops.isEmpty() && !compact) { delay(150); runCatching { fr.requestFocus() } } }
    // Üres tervezőt nincs mit összecsukni
    LaunchedEffect(plan.stops.isEmpty()) { if (plan.stops.isEmpty() && compact) onCompact(false) }
    val canCompact = plan.stops.isNotEmpty()
    var dragDy by remember { mutableFloatStateOf(0f) }
    val dragPx = with(LocalDensity.current) { 36.dp.toPx() }
    // Keresés gépelés közben (350 ms szünet után; a szolgáltatót nem terheljük minden betűvel)
    LaunchedEffect(query) {
        val q = query.trim(); searchErr = null
        if (q.length < 3) { hits = emptyList(); searching = false; return@LaunchedEffect }
        delay(350); searching = true
        runCatching { searchPlaces(q, me.point) }.onSuccess { hits = it }.onFailure { searchErr = it.message ?: "A keresés most nem megy." }
        searching = false
    }
    fun add(name: String, at: LatLng) { nav.addStop(name, at); query = ""; hits = emptyList(); focus.clearFocus() }

    Column(modifier.fillMaxWidth().heightIn(max = maxH).shadow(28.dp, shape, ambientColor = pal.shade.copy(.9f), spotColor = pal.shade.copy(.9f))
        .clip(shape).background(pal.glassStrong, shape).topHighlight(.10f).border(1.dp, pal.glassEdge, shape).animateContentSize(harmonika())) {
        // ── Fogantyú + fejléc: lefelé húzva kompakt nézet (a térkép nagy része látszik), felfelé / koppintásra vissza ──
        Column(Modifier.fillMaxWidth().pointerInput(canCompact) {
            if (!canCompact) return@pointerInput
            detectVerticalDragGestures(onDragStart = { dragDy = 0f }, onDragEnd = {
                if (dragDy > dragPx && !compact) { focus.clearFocus(); onCompact(true) } else if (dragDy < -dragPx && compact) onCompact(false)
                dragDy = 0f
            }, onDragCancel = { dragDy = 0f }) { ch, d -> ch.consume(); dragDy += d }
        }) {
            Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(width = 40.dp, height = 4.dp).clip(RoundedCornerShape(50)).background(pal.tint.copy(alpha = if (canCompact) .28f else .12f)))
            }
            if (!compact) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt("Útvonaltervező", Modifier.weight(1f), size = 16f, weight = 700, display = true)
                if (canCompact) IconBtn("chevron-down", "Összecsukás", { focus.clearFocus(); onCompact(true) }, size = 36.dp, iconSize = 18.dp)
                IconBtn("x", "Bezárás", onClose, size = 36.dp, iconSize = 18.dp)
            }
        }
        if (compact) {
            CompactPlan(plan, onExpand = { onCompact(false) }, onClose = onClose, onStart = onStart)
        } else {
        // ── Keresés ──
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                PillInput(query, { query = it }, if (plan.stops.isEmpty()) "Hova mész? Cím, hely…" else "Újabb megálló…", Modifier.focusRequester(fr), max = 120,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), onDone = { hits.firstOrNull()?.let { add(it.title, LatLng(it.lat, it.lng)) } })
            }
            Box(Modifier.size(44.dp).glass(22.dp).clip(CircleShape).press(onClick = { focus.clearFocus(); onPickOnMap() }), contentAlignment = Alignment.Center) {
                LIcon("crosshair", size = 18.dp) }
        }
        ScrollList(Modifier.weight(1f, fill = false).padding(horizontal = 12.dp)) {
            // ── Találatok ──
            val q = query.trim().lowercase()
            if (q.isNotEmpty()) {
                val localPlaces = places.filter { it.name.lowercase().contains(q) && it.spots.isNotEmpty() }.take(3)
                val localPeople = people.filter { it.name.lowercase().contains(q) }.take(3)
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    localPeople.forEach { p -> HitRow("user-round", p.name, "Szobatárs – a mostani helye", parseColor(p.color)) { add(p.name, p.at) } }
                    localPlaces.forEach { pl -> HitRow("map-pin", pl.name, "Saját hely", pal.primary) { val s = pl.spots.first(); add(pl.name, LatLng(s.lat, s.lng)) } }
                    hits.forEach { h -> HitRow("map-pin", h.title, h.subtitle, pal.mutedForeground) { add(h.title, LatLng(h.lat, h.lng)) } }
                    when {
                        searching -> Txt("Keresés…", size = 12f, color = pal.mutedForeground, modifier = Modifier.padding(8.dp))
                        searchErr != null -> Txt(searchErr!!, size = 12f, color = pal.destructive, modifier = Modifier.padding(8.dp))
                        q.length >= 3 && hits.isEmpty() && localPlaces.isEmpty() && localPeople.isEmpty() -> Txt("Nincs találat.", size = 12f, color = pal.mutedForeground, modifier = Modifier.padding(8.dp))
                    }
                }
            } else if (plan.stops.isEmpty()) {
                // Gyors választás: szobatársak és saját helyek
                Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                    StopList(plan.stops, onMove = nav::moveStop, onRemove = nav::removeStop)
                }
                Spacer(Modifier.height(10.dp))
                // ── Jármű és beállítások ──
                Segmented(Vehicle.entries, vehicle, { it.label }, { v -> g.updatePrefs { it.copy(vehicle = v.key) }; nav.replan() })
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
                        val best = plan.routes.firstOrNull()?.timeS ?: 0.0
                        plan.routes.forEachIndexed { i, r -> RouteCard(r, i, i == plan.selected, best) { nav.selectRoute(i) } }
                        if (plan.routes.size == 1 && plan.stops.size == 1) Txt("Nincs jelentősen eltérő másik útvonal.", size = 11f, color = pal.mutedForeground, modifier = Modifier.padding(start = 4.dp))
                        if (plan.stops.size > 1) Txt("Több megállónál a tervező egy útvonalat ad; a sorrendet húzással módosíthatod.", size = 11f, color = pal.mutedForeground, modifier = Modifier.padding(start = 4.dp), lineHeight = 15f)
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

@Composable
private fun HitRow(icon: String, title: String, subtitle: String?, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).press(onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(tint.copy(alpha = .16f)), contentAlignment = Alignment.Center) { LIcon(icon, size = 15.dp, tint = tint) }
        Column(Modifier.weight(1f)) {
            Txt(title, size = 14f, weight = 600, maxLines = 1)
            subtitle?.let { Txt(it, size = 12f, color = pal.mutedForeground, maxLines = 1) }
        }
    }

// ───────── Megállók (húzással átrendezhető lista) ─────────
@Composable
private fun StopList(stops: List<Waypoint>, onMove: (Int, Int) -> Unit, onRemove: (String) -> Unit) {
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
private fun RouteCard(r: NavRoute, index: Int, selected: Boolean, bestS: Double, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(pal.tint.copy(alpha = .05f), shape).then(if (selected) Modifier.indicator(true, shape) else Modifier.border(1.dp, pal.glassEdge, shape))
        .press(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt(fmtDuration(r.timeS), size = 17f, weight = 700, mono = true, color = if (selected) pal.primary else pal.foreground)
                val diff = ((r.timeS - bestS) / 60).roundToInt()
                if (index > 0 && diff > 0) Txt("+$diff perc", size = 12f, color = pal.mutedForeground, mono = true)
            }
            Txt("${fmtDist(r.lengthM)} · érkezés ${clock(System.currentTimeMillis() + (r.timeS * 1000).toLong())}", size = 12f, color = pal.mutedForeground)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (index == 0) Tag("Javasolt", pal.primary)
            if (r.hasToll) Tag("Fizetős", pal.warn)
            if (r.hasHighway) Tag("Autópálya", pal.mutedForeground)
        }
    }
}

@Composable
private fun Tag(text: String, c: androidx.compose.ui.graphics.Color) =
    Box(Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = .15f)).padding(horizontal = 8.dp, vertical = 2.dp)) { Txt(text, size = 10.5f, weight = 600, color = c) }

fun clock(ms: Long): String = SimpleDateFormat("HH:mm", Locale("hu")).format(Date(ms))

private fun dec(v: Double, digits: Int = 1) = String.format(Locale("hu"), "%.${digits}f", v).replace('.', ',')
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
            Box(Modifier.size(54.dp).clip(RoundedCornerShape(16.dp)).background(if (k == "off") pal.warn else pal.primary), contentAlignment = Alignment.Center) {
                LIcon(icon, size = 30.dp, tint = pal.primaryForeground) }
            Column(Modifier.weight(1f)) {
                when (k) {
                    "arrived" -> { Txt("Megérkeztél", size = 20f, weight = 700, display = true); a.legStops.lastOrNull()?.let { Txt(it.name, size = 13f, color = pal.mutedForeground, maxLines = 1) } }
                    "reroute" -> Txt("Újratervezés…", size = 18f, weight = 700, display = true)
                    "off" -> { Txt("Letértél az útvonalról", size = 16f, weight = 700); Txt("Ha nem térsz vissza, újratervezem.", size = 12f, color = pal.mutedForeground) }
                    else -> {
                        Txt(if (pr != null) fmtDist(pr.distToNext) else "…", size = 24f, weight = 700, mono = true, lineHeight = 28f)
                        Txt(m?.text ?: a.route.maneuvers.firstOrNull()?.text ?: "Kövesd az útvonalat", size = 14f, weight = 600, maxLines = 2, lineHeight = 18f)
                    }
                }
            }
        }
    }
}

// ───────── Navigáció: érkezés és vezérlők (lent) ─────────
@Composable
fun NavBar(a: ActiveNav, voice: Boolean, onVoice: () -> Unit, onOverview: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val pr = a.progress
    val remS = pr?.remainingS ?: a.route.timeS; val remM = pr?.remainingM ?: a.route.lengthM
    Row(modifier.height(56.dp).glass(shape = RoundedCornerShape(28.dp)).padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).press(onClick = onOverview)) {
            Txt(clock(System.currentTimeMillis() + (remS * 1000).toLong()), size = 18f, weight = 700, mono = true, color = pal.primary, lineHeight = 22f)
            Txt("${fmtDuration(remS)} · ${fmtDist(remM)}" + if (a.legStops.size > 1) " · ${a.legStops.size - 1} megálló" else "", size = 12f, color = pal.mutedForeground, maxLines = 1)
        }
        IconBtn(if (voice) "volume-2" else "volume-x", "Hang", onVoice, size = 44.dp, iconSize = 20.dp, tint = if (voice) pal.foreground else pal.mutedForeground)
        IconBtn("x", "Navigáció leállítása", onStop, size = 44.dp, iconSize = 20.dp, tint = pal.destructive)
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
                    Txt("A telefon felolvasója mondja az irányokat (ha van magyar hang).", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                }
                PPSwitch(prefs.navVoice, { on -> g.updatePrefs { it.copy(navVoice = on) } })
            }
            Txt("Alapértelmezett jármű", size = 13f, weight = 600, modifier = Modifier.padding(start = 4.dp))
            Segmented(Vehicle.entries, Vehicle.of(prefs.vehicle), { it.label }, { v -> g.updatePrefs { it.copy(vehicle = v.key) } })
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Txt("Fizetős utak kerülése", Modifier.weight(1f), size = 13f)
                PPSwitch(prefs.avoidTolls, { on -> g.updatePrefs { it.copy(avoidTolls = on) } })
            }
            Column(Modifier.fillMaxWidth().glassInset(16.dp).padding(12.dp)) {
                Txt("Teherautó adatai", size = 14f, weight = 600)
                Txt("Ezekkel kerüli a tervező a magassági, szélességi, tömeg- és behajtási korlátozásokat (az OSM-ben jelölt táblák alapján).", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                TruckEditor(prefs.truck) { t -> g.updatePrefs { it.copy(truck = t) } }
            }
            Txt("Útvonal: Valhalla (FOSSGIS), keresés: Photon (komoot) – mindkettő OpenStreetMap-adatokkal. A tervezéskor a megállók és a helyzeted ezekhez a szolgáltatókhoz kerül.",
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
