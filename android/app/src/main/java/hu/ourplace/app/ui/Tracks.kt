// ══════════════════════════════════════════════════════════════════════════════
// Tracks.kt — Kapszulamenü és mentett útvonalak
//
// A személykapszula hosszú nyomására felugró műveletek (a sajátnál legalul a Napló) és a mentett útvonalak listája.
//
// Részei:
//   • CapsuleMenu
//   • TracksPanel
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.domain.*

/** A személykapszula hosszú nyomására felugró műveletek (rögzítés, „találjanak el hozzám”, út hozzá, mentett útvonalak; a sajátnál legalul a napló). */
@Composable
fun CapsuleMenu(
    name: String, avatar: String?, color: String, isSelf: Boolean, recording: Boolean, meeting: Boolean, personMeeting: Boolean,
    onRecord: () -> Unit, onMeeting: () -> Unit, onRouteToHim: () -> Unit, onSaved: () -> Unit, onDismiss: () -> Unit,
    trusted: Boolean = false, onTrust: (() -> Unit)? = null, onAsk: (() -> Unit)? = null, onJournal: (() -> Unit)? = null,
) {
    GlassDialog(onDismiss = onDismiss, maxWidth = 340.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 16.dp, end = 48.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CapsuleAvatar(name, avatar, parseColor(color), 40.dp)
            Txt(if (isSelf) "Én ($name)" else name, size = 16f, weight = 700, display = true, maxLines = 1)
        }
        Column(Modifier.padding(bottom = 10.dp)) {
            MenuItem(if (recording) "square" else "route", if (recording) "Útvonal-rögzítés leállítása" else "Útvonal rögzítése",
                if (recording) "Most is rögzítek: lezárom és megmutatom az adatait." else if (isSelf) "Innen indul: a mostani helyzeted." else "Innen indul: az ő mostani helyzete.", onRecord, recording)
            if (isSelf) MenuItem("map-pin", if (meeting) "Találjanak el: kikapcsolás" else "Találjanak el hozzám",
                if (meeting) "Most látják, hogy útvonalat kérhetnek hozzád." else "Bekapcsolja a megosztást; a szobatársak a jelölődre koppintva utat kapnak hozzád.", onMeeting, meeting)
            else if (personMeeting) MenuItem("map-pin", "Út hozzá", "Ő kéri, hogy találj rá: megmutatom a legrövidebb utat.", onRouteToHim, true)
            // Csillag: kikapcsolt megosztásom mellett is lekérheti, hol vagyok – csak ő, és csak amíg nézi
            if (!isSelf && onTrust != null) MenuItem("star", if (trusted) "Lekérheti a helyzetemet ✓" else "Lekérheti a helyzetemet",
                if (trusted) "Ha nem osztom meg, akkor is megnézheti, hol vagyok – amíg néz, csak ő látja. Koppints a visszavonáshoz."
                else "Ha nem osztom meg, akkor is megnézheti, hol vagyok: amíg néz, csak ő látja, utána magától leáll.", onTrust, trusted)
            if (!isSelf && onAsk != null) MenuItem("locate-fixed", "Helyzetének lekérése", "Ha engem csillagozott, azonnal látod; különben értesítést kap.", onAsk, false)
            MenuItem("list", "Mentett útvonalak", "Dátummal, idővel és profilképpel.", onSaved, false)
            if (isSelf && onJournal != null) MenuItem("history", "Napló", "Hol voltál, mennyi ideig, mennyit utaztál: nap, hét, hónap, év.", onJournal, false)
        }
    }
}

/** Egy menüpont a személy menüjében (ikon, cím, leírás, kiemelés). */
@Composable
private fun MenuItem(icon: String, title: String, subtitle: String, onClick: () -> Unit, on: Boolean) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(38.dp).clip(CircleShape).indicator(on, base = pal.tint.copy(alpha = .06f)), contentAlignment = Alignment.Center) { LIcon(icon, size = 18.dp, tint = if (on) pal.primary else pal.foreground) }
        Column(Modifier.weight(1f)) { Txt(title, size = 14f, weight = 600); Txt(subtitle, size = 12f, color = pal.mutedForeground, lineHeight = 16f) }
    }
}

/** Mentett útvonalak: dátummal, idővel, profilképes jelzéssel; megmutatás a térképen és törlés. */
@Composable
fun TracksPanel(onShow: (String) -> Unit) {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val all by g.recorder.all.collectAsState(); val shown by g.recorder.shown.collectAsState()
    val list = all.filter { it.saved && !it.active }.sortedByDescending { it.startedAt }
    PanelHeader("Mentett útvonalak", if (list.isEmpty()) "Még nincs mentett útvonal. Nyomj hosszan egy személyre, és indíts rögzítést." else "${list.size} mentett útvonal", compact = true)
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = dlgMax(520.dp)) {
        Column(Modifier.padding(top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (r in list) key(r.id) {
                var confirm by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().glassInset().padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CapsuleAvatar(r.name, r.avatar, parseColor(r.color), 44.dp)
                    Column(Modifier.weight(1f)) {
                        Txt(r.name, size = 14f, weight = 600, maxLines = 1)
                        Txt(formatDateTime(r.startedAt), size = 11f, color = pal.mutedForeground, maxLines = 1)
                        Txt("${formatMeters(r.distanceM)} · ${formatDuration(r.durationMs(0))} · ${formatKmh(r.avgKmh(0))}", size = 11f, maxLines = 2, lineHeight = 14f)
                    }
                    IconBtn("eye", "Megmutatás a térképen", { if (r.id in shown) g.recorder.hide(r.id) else onShow(r.id) }, size = 34.dp, tint = if (r.id in shown) pal.primary else pal.foreground)
                    if (confirm) TextBtn("Törlés", { g.recorder.discard(r.id); g.toast("success", "Útvonal törölve") }, variant = Variant.Destructive, small = true)
                    else IconBtn("trash-2", "Törlés", { confirm = true }, size = 34.dp)
                }
            }
        }
    }
}
