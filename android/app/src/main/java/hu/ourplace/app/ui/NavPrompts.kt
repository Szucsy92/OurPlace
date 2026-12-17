// ══════════════════════════════════════════════════════════════════════════════
// NavPrompts.kt — Kérdések navigáció közben
//
// Részei:
//   • ReturnOfferCard – „Vissza az autópályára?” kérdés: letérés után autópálya nélkül vezetünk tovább, és csak akkor kérdezünk,
//     ha az előttünk lévő útról felhajtva az autópálya jelentősen gyorsabb (location/Navigator.kt: maybeOfferMotorway)
//   • DetourOfferCard – „Kerülő úton folytatod?” kérdés forgalmi esemény miatt (location/Navigator.kt: considerDetour)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import hu.ourplace.app.location.DetourOffer
import hu.ourplace.app.location.ReturnOffer

/** Ajánlat a visszaútra (pl. a parkolóhoz): Igen / Nem. */
@Composable
fun ReturnOfferCard(offer: ReturnOffer, onYes: () -> Unit, onNo: () -> Unit, modifier: Modifier = Modifier) {
    val min = Math.round(offer.gainS / 60).toInt().coerceAtLeast(1)
    Row(modifier.heightIn(min = 52.dp).glass(shape = RoundedCornerShape(26.dp)).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) {
            Txt("Vissza az autópályára?", size = 14f, weight = 700, lineHeight = 18f)
            Txt("$min perccel gyorsabb · felhajtó ${fmtKm(offer.enterM)} múlva", size = 12f, color = pal.mutedForeground, lineHeight = 15f)
        }
        PPButton(onNo, variant = Variant.Ghost, small = true) { BtnText("Nem", it, true) }
        PPButton(onYes, Modifier.indicator(true), variant = Variant.Ghost, small = true) { BtnText("Igen", pal.primary, true) }
    }
}

/** Kérdés forgalmi esemény miatt: az ok (pl. „Baleset · M5 · 8 km · +25 perc”), a kerülő nyeresége; Igen / Nem. */
@Composable
fun DetourOfferCard(offer: DetourOffer, onYes: () -> Unit, onNo: () -> Unit, modifier: Modifier = Modifier) {
    val min = Math.round(offer.gainS / 60.0).toInt().coerceAtLeast(1)
    Row(modifier.heightIn(min = 52.dp).glass(shape = RoundedCornerShape(26.dp)).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) {
            Txt("Kerülő úton folytatod?", size = 14f, weight = 700, lineHeight = 18f)
            Txt(offer.why, size = 12f, color = pal.warn, lineHeight = 15f, maxLines = 1)
            Txt("Kerülővel $min perccel gyorsabb", size = 12f, color = pal.mutedForeground, lineHeight = 15f)
        }
        PPButton(onNo, variant = Variant.Ghost, small = true) { BtnText("Nem", it, true) }
        PPButton(onYes, Modifier.indicator(true), variant = Variant.Ghost, small = true) { BtnText("Igen", pal.primary, true) }
    }
}

/** Távolság szövegesen (50 m-re / 0,1 km-re kerekítve). */
private fun fmtKm(m: Double): String = if (m < 1000) "${(Math.round(m / 50.0) * 50).toInt()} m" else "${Math.round(m / 100.0) / 10.0} km"
