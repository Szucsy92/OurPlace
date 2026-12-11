// ══════════════════════════════════════════════════════════════════════════════
// OsmPanels.kt — Fejlesztői fül: OpenStreetMap-fiók és új hely beküldése
//
// DevPanel: az OSM-alkalmazás azonosítója (egyszeri beállítás), be- és kijelentkezés, átlépés a beküldésre.
// OsmAddPanel: a pont ott, ahol állsz (GPS), méteres finomhangolással; típus, név, cím, megjegyzés; beküldés előtt
// ellenőrzi, van-e már ilyen nevű hely a közelben; siker után kedvencként is elmenti (azonnal kereshető).
//
// Részei:
//   • DevPanel
//   • OsmAddPanel – hely, finomhangolás, adatok, beküldés
//   • Nudge – eltolás gombok
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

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

// ───────── Fejlesztői fül ─────────
@Composable
fun DevPanel(onBack: () -> Unit, onAdd: () -> Unit) {
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val st by g.osm.state.collectAsState()
    var clientId by remember { mutableStateOf(st.clientId ?: "") }
    BackHeader("Fejlesztői", onBack)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = 600.dp) {
        Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt("OpenStreetMap-fiók", size = 14f, weight = 600)
                if (st.user != null) {
                    Txt("Bejelentkezve: ${st.user}. A beküldött helyek a te neveddel kerülnek a közös térképre.", size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextBtn("Új hely beküldése", onAdd, icon = "send")
                        TextBtn("Kijelentkezés", { g.osm.logout() }, variant = Variant.Outline)
                    }
                } else {
                    Txt("Egyszeri beállítás: az openstreetmap.org-on (bejelentkezve) → Saját beállítások → OAuth 2 alkalmazások → Új alkalmazás regisztrálása. " +
                        "Név: OurPlace · Átirányítási URI: ${OsmAccount.REDIRECT} · a „Bizalmas alkalmazás” NE legyen bejelölve · engedélyek: " +
                        "„Felhasználói beállítások olvasása” és „A térkép módosítása”. A kapott Client ID-t másold ide.",
                        size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                    TextBtn("Regisztrációs oldal megnyitása", { runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(OsmAccount.REGISTER_URL)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }, variant = Variant.Outline, small = true)
                    PillInput(clientId, { clientId = it }, "Client ID", max = 120, onDone = { g.osm.setClientId(clientId) })
                    TextBtn(if (st.busy) "Bejelentkezés…" else "Bejelentkezés OSM-fiókkal", { g.osm.setClientId(clientId); g.osm.login(ctx) },
                        enabled = clientId.isNotBlank() && !st.busy, icon = "log-in")
                }
                st.error?.let { Txt(it, size = 12f, color = pal.destructive, lineHeight = 16f) }
            }
            Txt("Amit beküldesz, nyilvános és mindenkinek látszik. Csak nyilvános adatot (név, hivatalos cím) adj meg.", size = 11f, color = pal.mutedForeground, lineHeight = 15f,
                modifier = Modifier.padding(horizontal = 4.dp))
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
