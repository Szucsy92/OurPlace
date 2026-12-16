// ══════════════════════════════════════════════════════════════════════════════
// RecUi.kt — Útvonal-rögzítés felülete
//
// A rögzített útvonal két végén lévő buborékok és az adatlap (táv, idő, sebesség, mentés/leállítás).
//
// Részei:
//   • RMark / RecActions / kérések
//   • Időformázás
//   • RecPins / PinBubble
//   • RecBubble
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import hu.ourplace.app.domain.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A rögzített útvonal két buborékjának (start / most-vége) képernyő-koordinátája; csak a rajzolási fázisban olvassuk, ezért nem rekomponál. */
internal class RMark {
    var sx by mutableFloatStateOf(HIDDEN); var sy by mutableFloatStateOf(HIDDEN)
    var ex by mutableFloatStateOf(HIDDEN); var ey by mutableFloatStateOf(HIDDEN)
}

/** A rögzítés műveletei (leállítás, mentés, eldobás, elrejtés). */
class RecActions(val stop: (String) -> Unit, val save: (String) -> Unit, val discard: (String) -> Unit, val hide: (String) -> Unit)
/** Rögzítés kijelölése a térképen (az n növelése újra kijelöl). */
class SelectReq(val id: String, val n: Int)
/** A térkép igazítása egy rögzítés teljes nyomvonalára. */
class FitReq(val id: String, val n: Int)

private val timeFmt by lazy { SimpleDateFormat("HH:mm", Locale.getDefault()) }
private val dateTimeFmt by lazy { SimpleDateFormat("yyyy.MM.dd. HH:mm", Locale("hu")) }
/** Időpont óra:perc formában. */
fun formatClock(t: Long): String = timeFmt.format(Date(t))
/** Dátum és időpont. */
fun formatDateTime(t: Long): String = dateTimeFmt.format(Date(t))

/** Start- és „most / vége” buborék az útvonal két végén. Koppintásra az útvonal adatai nyílnak. */
@Composable
internal fun RecPins(r: Recording, mk: RMark, onPin: (TrackPoint) -> Unit) {
    val first = r.points.firstOrNull() ?: return
    val last = r.points.last()
    val color = remember(r.color) { parseColor(r.color) }
    PinBubble("flag", "Start ${formatClock(r.startedAt)}", r, color, { mk.sx }, { mk.sy }) { onPin(first) }
    if (r.points.size > 1) {
        val end = r.endedAt
        PinBubble(if (end == null) "locate-fixed" else "square", if (end == null) "Most · ${formatMeters(r.distanceM)}" else "Vége ${formatClock(end)}", r, color, { mk.ex }, { mk.ey }) { onPin(last) }
    }
}

/** Rögzítés kezdő- / végpontjának buboréka a térképen. */
@Composable
private fun PinBubble(icon: String, label: String, r: Recording, color: Color, x: () -> Float, y: () -> Float, onClick: () -> Unit) {
    Box(Modifier.size(width = 168.dp, height = 46.dp).graphicsLayer {
        translationX = x() - size.width / 2f
        translationY = y() - size.height + 3.dp.toPx()
        alpha = if (x() <= HIDDEN + 1f) 0f else 1f
    }) {
        Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.glass(shape = CircleShape).border(2.dp, color, CircleShape).clickable(onClick = onClick).padding(start = 3.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                CapsuleAvatar(r.name, r.avatar, color, 22.dp)
                LIcon(icon, size = 12.dp, tint = color)
                Txt(label, size = 11f, weight = 600, maxLines = 1)
            }
            Box(Modifier.size(7.dp).background(color, CircleShape).border(1.5.dp, Color.White, CircleShape))
        }
    }
}

/** Egy statisztika sor (címke + érték). */
@Composable
private fun Stat(label: String, value: String) =
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Txt(label, size = 11f, color = pal.mutedForeground); Spacer(Modifier.width(12.dp)); Txt(value, size = 12f, weight = 600, maxLines = 1)
    }

/** Felugró adatlap: megtett út, kezdés és vége, eltelt idő, átlagsebesség – és a mentés / leállítás gombok. */
@Composable
internal fun RecBubble(r: Recording, a: RecActions) {
    val clock by rememberClock()
    val now = if (r.active) clock else (r.endedAt ?: clock)
    Column(Modifier.widthIn(min = 210.dp).glass(14.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CapsuleAvatar(r.name, r.avatar, parseColor(r.color), 30.dp)
            Column {
                Txt(r.name, size = 13f, weight = 700, maxLines = 1)
                Txt(if (r.active) "Rögzítés folyamatban" else if (r.saved) "Mentett útvonal" else "Lezárt útvonal", size = 11f, color = pal.mutedForeground)
            }
        }
        Divider(Modifier.padding(vertical = 2.dp))
        Stat("Megtett út", formatMeters(r.distanceM))
        Stat("Kezdés", formatDateTime(r.startedAt))
        Stat("Vége", r.endedAt?.let { formatDateTime(it) } ?: "folyamatban")
        Stat("Eltelt idő", formatDuration(r.durationMs(now)))
        Stat("Átlagsebesség", formatKmh(r.avgKmh(now)))
        Row(Modifier.padding(top = 6.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
            when {
                r.active -> TextBtn("Leállítás", { a.stop(r.id) }, icon = "square", small = true)
                !r.saved -> { TextBtn("Elvetés", { a.discard(r.id) }, variant = Variant.Outline, small = true); TextBtn("Mentés", { a.save(r.id) }, icon = "save", small = true) }
                else -> { TextBtn("Elrejtés", { a.hide(r.id) }, variant = Variant.Outline, small = true); TextBtn("Törlés", { a.discard(r.id) }, variant = Variant.Destructive, icon = "trash-2", small = true) }
            }
        }
    }
}
