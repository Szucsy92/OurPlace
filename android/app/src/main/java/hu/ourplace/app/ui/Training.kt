// ══════════════════════════════════════════════════════════════════════════════
// Training.kt — Útvonal betanítása: a térkép gombja és a „Betanított útvonalak” beállítás-nézet
//
// A gomb a térképablak jobb alsó sarkában ül, az útvonaltervező buborék / a navigációs sáv (érkezési idő, hátralévő km) fölött –
// csak ha a Fejlesztői beállításokban be van kapcsolva (a traffipax-gombbal együtt; alapból mindkettő rejtve).
// Betanítás közben a gomb sárga (a térképen is ezzel a színnel rajzolódik a megtett út); ugyanarra a gombra koppintva ér véget.
// A fejlesztői beállításokban a mentett bejegyzések: úticél, eredeti tervezett és betanított út; másolható teljesen vagy csak a szakasz.
//
// Részei:
//   • TrainButton
//   • TrainedPanel
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.domain.*

/** A betanítás színe (a gombon, a térképen és a navigációs sávban). */
val TrainColor = Color(0xFFFFD60A)

/** „Útvonal betanítása” gomb: nyugalmi állapotban sapka-ikon, betanítás közben sárga stop-jel és „Tanítás” felirat. */
@Composable
fun TrainButton(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (active) Box(Modifier.height(34.dp).glass(shape = RoundedCornerShape(50)).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Txt("Tanítás folyik", size = 12f, weight = 700, color = TrainColor)
        }
        Box(Modifier.size(48.dp).glass(shape = CircleShape).then(if (active) Modifier.indicator(true) else Modifier).clip(CircleShape).press(onClick = onClick),
            contentAlignment = Alignment.Center) {
            LIcon(if (active) "square" else "graduation-cap", size = 20.dp, tint = if (active) TrainColor else pal.foreground)
        }
    }
}

/** Traffipax-tanító gomb (kamera ikon). */
@Composable
fun CameraButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp).glass(shape = CircleShape).clip(CircleShape).press(onClick = onClick), contentAlignment = Alignment.Center) {
        LIcon("camera", size = 20.dp, tint = pal.foreground)
    }
}

/** Sebességhatár-tábla: fehér kör, piros szegély, fekete szám. Hosszan nyomva felugrik a túllépés-jelzés választója:
 *  hangszóró = szöveges jelzés („Túllépted a sebességhatárt”), felkiáltójel = csak hangjelzés, áthúzott hangszóró = ki. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SpeedLimitSign(kmh: Int, mode: String, onMode: (String) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(Color(0xFFD50000)).padding(5.dp).clip(CircleShape).background(Color.White)
            .combinedClickable(onClick = {}, onLongClick = { open = true }),
            contentAlignment = Alignment.Center) {
            Txt("$kmh", size = if (kmh >= 100) 15f else 18f, weight = 800, color = Color.Black)
        }
        if (open) androidx.compose.ui.window.Popup(alignment = Alignment.TopStart,
            offset = androidx.compose.ui.unit.IntOffset(0, with(androidx.compose.ui.platform.LocalDensity.current) { -(48.dp + 10.dp).roundToPx() }),
            onDismissRequest = { open = false }, properties = androidx.compose.ui.window.PopupProperties(focusable = true)) {
            Row(Modifier.glass(shape = CircleShape).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf(Triple("voice", "volume-2", "Szöveges jelzés"), Triple("beep", "circle-alert", "Csak hangjelzés"), Triple("off", "volume-x", "Jelzés kikapcsolva")).forEach { (key, icon, label) ->
                    val on = mode == key
                    Box(Modifier.size(44.dp).clip(CircleShape).then(if (on) Modifier.indicator(true) else Modifier)
                        .press(onClick = { onMode(key); open = false }), contentAlignment = Alignment.Center) {
                        LIcon(icon, size = 20.dp, tint = if (on) pal.primary else pal.mutedForeground)
                    }
                }
            }
        }
    }
}

/** A Fejlesztői beállítások → Betanítások és traffipaxok nézet. */
@Composable
fun TrainedPanel(onBack: () -> Unit) {
    val ctx = LocalContext.current; val g = (ctx.applicationContext as OurPlaceApp).graph
    val list by g.navigator.trained.collectAsState()
    /** Szöveg a vágólapra (visszajelzéssel). */
    fun copy(label: String, text: String) {
        runCatching { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text)) }
            .onSuccess { g.toast("success", "$label másolva") }
            .onFailure { g.toast("error", "Nem sikerült a vágólapra másolni (túl nagy lehet az útvonal).") }
    }
    BackHeader("Betanítások és traffipaxok", onBack)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = dlgMax(560.dp, 100.dp)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Txt("Navigáció közben a térkép jobb alsó gombjával tanítható: addig rögzítjük, merre haladsz, amíg újra rá nem koppintasz. " +
                "Ugyanehhez az úticélhoz a következő tervezésnél, ha a terv áthalad a betanított szakasz elején, ezt ajánljuk elsőként; " +
                "a tervező saját útja alternatíva marad. Minden bejegyzés az úticélt, az eredeti tervezett és a betanított útvonalat is tartalmazza; csak ezen a telefonon tároljuk.",
                size = 12f, color = pal.mutedForeground, lineHeight = 16f)
            val cams by g.navigator.learnedCameras.collectAsState()
            Txt("Tanított traffipaxok (${cams.size})", size = 13f, weight = 600)
            if (cams.isEmpty()) Txt("Még nincs mentett traffipax. A térképen a kamera gombbal rögzíthetsz.", size = 12f, color = pal.mutedForeground)
            if (cams.isNotEmpty()) TextBtn("Mind másolása", { copy("Traffipaxok", g.navigator.camerasExport()) }, Modifier.fillMaxWidth(), variant = Variant.Outline, small = true, icon = "copy")
            cams.asReversed().forEach { c ->
                Row(Modifier.fillMaxWidth().glassInset().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt(String.format(java.util.Locale.US, "%.5f, %.5f", c.at.lat, c.at.lng) + " · " + formatDateTime(c.at0), Modifier.weight(1f), size = 12f)
                    IconBtn("trash-2", "Törlés", { g.navigator.removeCamera(c) }, size = 36.dp, tint = pal.mutedForeground)
                }
            }
            if (list.isEmpty()) Txt("Még nincs betanított útvonal.", size = 13f, weight = 600)
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Txt("Mentett útvonalak (${list.size})", Modifier.weight(1f), size = 13f, weight = 600)
                TextBtn("Mind törlése", { g.navigator.clearTrained() }, variant = Variant.Ghost, small = true)
            }
            list.forEach { t ->
                Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(30.dp).clip(CircleShape).background(TrainColor.copy(alpha = .18f)), contentAlignment = Alignment.Center) { LIcon("graduation-cap", size = 15.dp, tint = TrainColor) }
                        Column(Modifier.weight(1f)) {
                            Txt(t.destName.ifBlank { "Úticél" }, size = 14f, weight = 600, maxLines = 1)
                            Txt(formatDateTime(t.createdAt), size = 12f, color = pal.mutedForeground)
                        }
                        IconBtn("trash-2", "Törlés", { g.navigator.removeTrained(t.id) }, size = 36.dp, tint = pal.mutedForeground)
                    }
                    Txt("Eredeti terv: ${fmtDist(t.plannedLengthM)}, ${fmtDuration(t.plannedTimeS)} · Betanított szakasz: ${fmtDist(t.drivenLengthM)}, ${fmtDuration(t.drivenDurationS)}",
                        size = 12f, color = pal.mutedForeground, lineHeight = 16f)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextBtn("Teljes másolása", { copy("Teljes útvonal", trainedCopyFull(t)) }, Modifier.weight(1f), variant = Variant.Outline, small = true, icon = "copy")
                        TextBtn("Csak a szakasz", { copy("Útszakasz", trainedCopySegment(t)) }, Modifier.weight(1f), variant = Variant.Outline, small = true, icon = "copy")
                    }
                }
            }
        }
    }
}
