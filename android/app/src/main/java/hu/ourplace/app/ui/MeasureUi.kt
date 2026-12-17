// ══════════════════════════════════════════════════════════════════════════════
// MeasureUi.kt — Mérés felülete
//
// Beállítások → Mérés (indítás, felvételek megosztása/törlése) és a térképen futó mérés jelölősávja.
//
// Részei:
//   • Jelölések
//   • MeasureSettings
//   • MeasureBar
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.data.MeasureState
import kotlinx.coroutines.delay

/** A mérés jelölései: a felhasználó mondja meg, mi történik valójában – ehhez mérjük a szűrőt. */
private val LABELS = listOf("still_in" to "Bent állok", "still_out" to "Kint állok", "walk" to "Sétálok", "vehicle" to "Járműben", "none" to "Egyéb")

/** A mérés eltelt ideje (pp:mm). */
@Composable
private fun elapsed(st: MeasureState): String {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(st.active) { while (st.active) { now = System.currentTimeMillis(); delay(1000) } }
    val s = ((now - st.startedAt) / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Címke-chipek a mérés jelöléséhez (áll / sétál / …). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LabelChips(current: String?, onPick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((k, t) in LABELS) {
            val on = current == k || (k == "none" && current == null)
            PPButton({ onPick(k) }, variant = if (on) Variant.Default else Variant.Outline, small = true, height = 28.dp) { BtnText(t, it, true) }
        }
    }
}

/** Piros felvétel-pötty. */
@Composable
private fun RecDot() = Box(Modifier.size(10.dp).background(Color(0xFFEF4444), CircleShape))

/** Fejlesztői beállítások → Mérés: indítás/leállítás, jelölés, a felvételek megosztása (anonimizálva) és törlése. */
@Composable
fun MeasureSettings() {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val st by g.engine.measure.state.collectAsState()
    Column(Modifier.fillMaxWidth().glassInset().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Txt("Mérés rögzítése", size = 14f, weight = 600)
                Txt(if (st.active) "Fut: ${elapsed(st)} · ${st.fixes} fix" else "A helymeghatározás hangolásához. Jelöld közben, mit csinálsz; a térképen is tudod.",
                    size = 12f, color = pal.mutedForeground, lineHeight = 16f)
            }
            if (st.active) PPButton({ g.engine.stopMeasure(); g.toast("success", "Mérés mentve") }, variant = Variant.Destructive, small = true) { BtnText("Leállítás", it, true) }
            else PPButton({
                if (g.engine.startMeasure(g.updater.installedVersionName())) g.toast("success", "Mérés indult – jelöld, ha állsz vagy sétálsz")
                else g.toast("error", "A mérés nem indítható")
            }, small = true) { BtnText("Indítás", it, true) }
        }
        if (st.active) LabelChips(st.label) { g.engine.measure.label(it) }
        for (f in st.files.take(6)) {
            if (st.active && f == st.files.firstOrNull()) continue   // a futó felvétel még íródik
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Txt(f.nameWithoutExtension.removePrefix("meres-").replace('_', ' '), size = 12f, maxLines = 1)
                    Txt("${(f.length() + 1023) / 1024} kB", size = 10f, color = pal.mutedForeground)
                }
                IconBtn("share-2", "Megosztás (anonimizálva)", { runCatching { g.engine.measure.share(f) }.onFailure { g.toast("error", "A megosztás nem sikerült") } }, size = 32.dp)
                IconBtn("trash-2", "Törlés", { g.engine.measure.delete(f) }, size = 32.dp)
            }
        }
        if (st.files.isNotEmpty()) Txt("Megosztáskor a hely és az idő eltolódik (a mozgás méterre pontos marad), így az otthonod nem derül ki.",
            size = 10f, color = pal.mutedForeground, lineHeight = 14f)
    }
}

/** A térképen futó mérés sávja: egy koppintással jelölhető, mit csinálsz éppen. */
@Composable
fun MeasureBar(modifier: Modifier) {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val st by g.engine.measure.state.collectAsState()
    if (!st.active) return
    Column(modifier.glass(Radius2xl).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RecDot()
            Txt("Mérés ${elapsed(st)} · ${st.fixes} fix", Modifier.weight(1f), size = 12f, weight = 600, maxLines = 1)
            PPButton({ g.engine.stopMeasure(); g.toast("success", "Mérés mentve (Fejlesztői beállítások → Mérés)") },
                variant = Variant.Outline, small = true, height = 28.dp) { BtnText("Leállítás", it, true) }
        }
        LabelChips(st.label) { g.engine.measure.label(it) }
    }
}
