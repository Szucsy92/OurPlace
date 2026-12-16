// ══════════════════════════════════════════════════════════════════════════════
// NavPrompts.kt — Kérdések navigáció közben
//
// Részei:
//   • ReturnOfferCard – „Vissza az autópályára?” kérdés: letérés után autópálya nélkül vezetünk tovább, és csak akkor kérdezünk,
//     ha az előttünk lévő útról felhajtva az autópálya jelentősen gyorsabb (location/Navigator.kt: maybeOfferMotorway)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import hu.ourplace.app.location.ReturnOffer

/** Ajánlat a visszaútra (pl. a parkolóhoz): Igen / Nem. */
@Composable
fun ReturnOfferCard(offer: ReturnOffer, onYes: () -> Unit, onNo: () -> Unit, modifier: Modifier = Modifier) {
    val min = Math.round(offer.gainS / 60).toInt().coerceAtLeast(1)
    Row(modifier.heightIn(min = 52.dp).glass(shape = RoundedCornerShape(26.dp)).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) {
            Txt("Vissza az autópályára?", size = 14f, weight = 700, lineHeight = 18f)
            Txt("Kb. $min perccel gyorsabb, ${fmtKm(offer.enterM)} múlva a felhajtó.", size = 12f, color = pal.mutedForeground, lineHeight = 15f)
        }
        PPButton(onNo, variant = Variant.Ghost, small = true) { BtnText("Nem", it, true) }
        PPButton(onYes, Modifier.indicator(true), variant = Variant.Ghost, small = true) { BtnText("Igen", pal.primary, true) }
    }
}

/** Távolság szövegesen (50 m-re / 0,1 km-re kerekítve). */
private fun fmtKm(m: Double): String = if (m < 1000) "${(Math.round(m / 50.0) * 50).toInt()} m" else "${Math.round(m / 100.0) / 10.0} km"
