// ══════════════════════════════════════════════════════════════════════════════
// OsmPanels.kt — Fejlesztői beállítások és OpenStreetMap-beküldés
//
// DevPanel: a csak fejlesztéshez való eszközök (a Beállítások alján a verziószámra háromszor koppintva nyílik): traffipax-
// megadás és útvonal-betanítás kapcsolója (alapból ki), a betanítások listája, élő nyomvonalak a térképen (hibakereséshez),
// OSM-fiók (azonosító, be- és kijelentkezés, átlépés a beküldésre), mérés, naplók.
// OsmAddPanel: a pont ott, ahol állsz (GPS), méteres finomhangolással; típus, név, cím, megjegyzés; beküldés előtt
// ellenőrzi, van-e már ilyen nevű hely a közelben; siker után kedvencként is elmenti (azonnal kereshető).
//
// Részei:
//   • DevPanel – fejlesztői beállítások; DevSwitch / DevNav – kapcsolós és továbblépő sor
//   • OsmAddPanel – hely, finomhangolás, adatok, beküldés
//   • Nudge – eltolás gombok
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.data.OsmAccount
import hu.ourplace.app.domain.*
import kotlinx.coroutines.launch
import java.util.Locale

// ───────── Fejlesztői beállítások ─────────
/**
 * Fejlesztői beállítások: a Beállítások legalján a verziószámra háromszor koppintva nyílik, a fejlécből vissza a Beállításokba.
 * Itt van minden, ami csak fejlesztéshez kell: a traffipax-megadás és az útvonal-betanítás gombja a térképen (kapcsolóval,
 * alapból ki), a betanítások és traffipaxok listája, az élő nyomvonalak, új hely felvétele az OpenStreetMap-be, a mérés és a naplók.
 */
@Composable
fun DevPanel(onBack: () -> Unit, onAdd: () -> Unit, onTrained: () -> Unit, onTrails: () -> Unit) {
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val st by g.osm.state.collectAsState()
    val prefs by g.prefs.collectAsState()
    val trainedN = g.navigator.trained.collectAsState().value.size
    val camN = g.navigator.learnedCameras.collectAsState().value.size
    var clientId by remember { mutableStateOf(st.clientId ?: "") }
    /** Szöveg a vágólapra, visszajelzéssel. */
    fun copy(label: String, text: String) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text)); g.toast("success", "$label másolva")
    }
    BackHeader("Fejlesztői beállítások", onBack)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = dlgMax(600.dp, 100.dp)) {
        Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Térképes eszközök: a gombok csak bekapcsolva látszanak; a már felvett adatokat kikapcsolva is használja az app
            DevSwitch("Traffipaxok megadása", "Kamera gomb a térkép jobb alsó sarkában: koppintásra ott veszi fel a traffipaxot, ahol éppen vagy. " +
                "A már felvett traffipaxokra kikapcsolva is figyelmeztet.", prefs.devCameras) { on -> g.updatePrefs { it.copy(devCameras = on) } }
            DevSwitch("Útvonalak betanítása", "Sapka gomb a térképen navigáció közben: addig rögzíti, merre haladsz, amíg újra rá nem koppintasz. " +
                "A már betanított utakat kikapcsolva is ajánlja a tervező.", prefs.devTraining) { on -> g.updatePrefs { it.copy(devTraining = on) } }
            DevNav("Betanítások és traffipaxok${if (trainedN + camN > 0) " (${trainedN + camN})" else ""}", "graduation-cap", onTrained)
            // Élő nyomvonalak a térképen (hibakereséshez: GPS-ugrálás, autós útra illesztés látható nyoma)
            DevNav("Nyomvonalak a térképen${if (prefs.showTrails || prefs.trailIds.isNotEmpty()) " (be)" else ""}", "route", onTrails)
            // OpenStreetMap: új hely felvétele
            Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt("Új hely felvétele az OpenStreetMap-be", size = 14f, weight = 600)
                if (st.user != null) {
                    Txt("Bejelentkezve: ${st.user}. A beküldött helyek a te neveddel kerülnek a közös térképre.", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextBtn("Új hely beküldése", onAdd, icon = "send")
                        TextBtn("Kijelentkezés", { g.osm.logout() }, variant = Variant.Outline)
                    }
                } else {
                    Txt("Lépj be a saját OSM-fiókoddal: a böngészőben megnyílik az OSM bejelentkezés, utána visszahoz ide. " +
                        "Az OurPlace saját OSM-alkalmazás-azonosítóját használja; csak akkor írd át, ha sajátot regisztráltál.",
                        size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                    PillInput(clientId, { clientId = it }, "Client ID (alapból az OurPlace-é)", max = 120, onDone = { g.osm.setClientId(clientId) })
                    TextBtn(if (st.busy) "Bejelentkezés…" else "Bejelentkezés OSM-fiókkal", { g.osm.setClientId(clientId); g.osm.login(ctx) },
                        enabled = clientId.isNotBlank() && !st.busy, icon = "log-in")
                }
                st.error?.let { Txt(it, size = 12f, color = pal.destructive, lineHeight = 16f) }
                Txt("Amit beküldesz, nyilvános és mindenkinek látszik. Csak nyilvános adatot (név, hivatalos cím) adj meg.", size = 11f, color = pal.mutedForeground, lineHeight = 15f)
            }
            // Mérés (helymeghatározás hangolása)
            MeasureSettings()
            // Naplók: a szűrő döntései (és a háttérfrissítés eseményei), energia-jelentés
            PPButton({ copy("Szűrő napló", g.engine.filterLog.joinToString("\n").ifEmpty { "(üres)" }) }, Modifier.fillMaxWidth(), variant = Variant.Outline, small = true) { BtnText("Szűrő napló másolása", it, true) }
            PPButton({ copy("Energia-napló", g.engine.powerReport()) }, Modifier.fillMaxWidth(), variant = Variant.Outline, small = true) { BtnText("Energia-napló másolása", it, true) }
        }
    }
}

/** Kapcsolós sor a fejlesztői beállításokban: cím, magyarázat, kapcsoló. */
@Composable
private fun DevSwitch(title: String, text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Txt(title, size = 14f, weight = 600)
            Txt(text, size = 12f, color = pal.mutedForeground, lineHeight = 16f)
        }
        PPSwitch(on, onChange)
    }
}

/** Továbblépő sor (ikon, felirat, nyíl) a fejlesztői beállításokban. */
@Composable
private fun DevNav(label: String, icon: String, onClick: () -> Unit) {
    PPButton(onClick, Modifier.fillMaxWidth(), variant = Variant.Outline, small = true) { c ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically) { LIcon(icon, size = 16.dp, tint = c); Spacer(Modifier.width(6.dp)); BtnText(label, c, true) }
            LIcon("chevron-right", size = 16.dp, tint = c)
        }
    }
}

// ───────── Új hely beküldése ─────────
@Composable
fun OsmAddPanel(onBack: () -> Unit) {
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val me by g.engine.state.collectAsState()
    val scope = rememberCoroutineScope()
    // A kiinduló pont: ahol most állsz (a panel megnyitásakor rögzítve, hogy ne mozogjon szerkesztés közben)
    var base by remember { mutableStateOf(me.point) }
    var north by remember { mutableStateOf(0.0) }; var east by remember { mutableStateOf(0.0) }
    var step by remember { mutableStateOf(5.0) }
    val town = remember(base) { base?.let { GazetteerHolder.data?.nearest(it) } }
    var preset by remember { mutableStateOf(OSM_PRESETS.first()) }
    var name by remember { mutableStateOf("") }; var street by remember { mutableStateOf("") }; var house by remember { mutableStateOf("") }
    var postcode by remember(town) { mutableStateOf(town?.postcode ?: "") }; var city by remember(town) { mutableStateOf(town?.name ?: "") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }; var dup by remember { mutableStateOf<String?>(null) }; var err by remember { mutableStateOf<String?>(null) }
    val point = base?.let { offsetMeters(it, north, east) }

    /** A hely beküldése az OSM-re (force: a közeli hasonló ellenére is). */
    fun send(force: Boolean) {
        val p = point ?: return
        busy = true; err = null
        scope.launch {
            if (!force) g.osm.findDuplicate(name, p)?.let { dup = it; busy = false; return@launch }
            runCatching { g.osm.submit(OsmDraft(p.lat, p.lng, preset, name, street, house, postcode, city, note), g.updater.installedVersionName()) }
                .onSuccess { id ->
                    // Azonnal kereshető legyen nálad is: kedvencként elmentjük
                    g.navigator.saveFavorite(FavKind.STAR, name.ifBlank { "$street $house".trim() }, p)
                    g.toast("success", "Beküldve (OSM pont #$id). Pár perc–pár nap, mire a keresőkben is megjelenik.")
                    onBack()
                }
                .onFailure { err = it.message ?: "Nem sikerült beküldeni." }
            busy = false
        }
    }

    BackHeader("Új hely az OpenStreetMapbe", onBack)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = 640.dp) {
        Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Hely és finomhangolás
            Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt("Hely", size = 14f, weight = 600)
                if (point == null) Txt("Még nincs helyzeted – várj a GPS-re.", size = 12f, color = pal.mutedForeground)
                else {
                    Txt(String.format(Locale.US, "%.6f, %.6f", point.lat, point.lng) + (me.acc?.let { " · GPS ±${it.toInt()} m" } ?: ""), size = 12f, color = pal.mutedForeground)
                    Txt(if (north == 0.0 && east == 0.0) "Ahol most állsz." else
                        "Eltolva: ${fmtM(north)} ${if (north >= 0) "észak" else "dél"}, ${fmtM(east)} ${if (east >= 0) "kelet" else "nyugat"}", size = 12f, color = pal.mutedForeground)
                    Nudge(onMove = { dn, de -> north += dn * step; east += de * step })
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Txt("Lépés:", size = 12f, color = pal.mutedForeground)
                        listOf(1.0, 5.0, 20.0).forEach { s -> TextBtn("${s.toInt()} m", { step = s }, variant = if (step == s) Variant.Default else Variant.Outline, small = true) }
                        TextBtn("Újra itt", { base = me.point; north = 0.0; east = 0.0 }, variant = Variant.Ghost, small = true)
                    }
                }
            }
            // Mi ez
            Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt("Mi ez?", size = 14f, weight = 600)
                OSM_PRESETS.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { pr -> TextBtn(pr.label, { preset = pr }, Modifier.weight(1f), variant = if (preset == pr) Variant.Default else Variant.Outline, small = true) }
                    }
                }
                PillInput(name, { name = it }, "Név (pl. MH … Parancsnokság)", max = 160)
            }
            // Cím
            Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt("Cím", size = 14f, weight = 600)
                PillInput(street, { street = it }, "Utca (pl. Árpád utca)", max = 80)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillInput(house, { house = it }, "Házszám", Modifier.weight(1f), max = 12)
                    PillInput(postcode, { postcode = it.filter(Char::isDigit) }, "Ir.szám", Modifier.weight(1f), max = 4)
                }
                PillInput(city, { city = it }, "Település", max = 60)
                PillInput(note, { note = it }, "Megjegyzés (nem kötelező)", max = 200)
            }
            dup?.let { d ->
                Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Txt("A közelben már van hasonló nevű hely: „$d”. Ha ugyanaz, inkább ne küldd be újra.", size = 12f, lineHeight = 16f)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextBtn("Mégis beküldöm", { dup = null; send(true) }, variant = Variant.Destructive, small = true)
                        TextBtn("Mégsem", { dup = null }, variant = Variant.Outline, small = true)
                    }
                }
            }
            err?.let { Txt(it, size = 12f, color = pal.destructive, lineHeight = 16f) }
            TextBtn(if (busy) "Beküldés…" else "Beküldés", { send(false) }, Modifier.fillMaxWidth(), icon = "send",
                enabled = !busy && point != null && (name.isNotBlank() || (street.isNotBlank() && house.isNotBlank())))
        }
    }
}

/** Méter szövegesen. */
private fun fmtM(m: Double) = "${Math.abs(m).toInt()} m"

/** Eltolás gombok: fel = észak, le = dél, balra = nyugat, jobbra = kelet. */
@Composable
private fun Nudge(onMove: (Int, Int) -> Unit) =
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        IconBtn("arrow-left", "Nyugatra", { onMove(0, -1) })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            IconBtn("arrow-up", "Északra", { onMove(1, 0) })
            IconBtn("arrow-down", "Délre", { onMove(-1, 0) })
        }
        IconBtn("arrow-right", "Keletre", { onMove(0, 1) })
    }
