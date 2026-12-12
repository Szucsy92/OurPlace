// ══════════════════════════════════════════════════════════════════════════════
// MapScreenParts.kt — Főképernyő-elemek
//
// A főképernyő apróbb részei: a térképablak belső árnyéka, fejléc-gomb, fekvő módú személysáv.
//
// Részei:
//   • innerGlow
//   • HeaderButton
//   • LandscapeRail
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.graphics.BlurMaskFilter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** A térképablak belső árnyéka (iOS: InnerGlow; web: inset 0 0 28px 4px). */
fun Modifier.innerGlow(color: Color, radius: Dp = 28.dp, stroke: Dp = 32.dp, blur: Dp = 14.dp): Modifier = this.drawWithContent {
    drawContent()
    val r = radius.toPx()
    val path = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r))) }
    clipPath(path) {
        drawIntoCanvas { c ->
            val p = android.graphics.Paint().apply {
                isAntiAlias = true
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = stroke.toPx()
                this.color = color.toArgb()
                maskFilter = BlurMaskFilter(blur.toPx(), BlurMaskFilter.Blur.NORMAL)
            }
            c.nativeCanvas.drawRoundRect(0f, 0f, size.width, size.height, r, r, p)
        }
    }
}

/** Fejléc-gomb (Szobák / Beállítások), jelvénnyel. iOS: HeaderButton. */
@Composable
fun HeaderButton(
    icon: String, on: Boolean, badge: Int, narrow: Boolean, onClick: () -> Unit,
    landscape: Boolean = false, modifier: Modifier = Modifier,
) {
    // Az AudioPull fejléc-gombja: 44 dp-s matt üvegkör, lenyomásra összehúzódik; aktív állapotban témaszínű keret
    Box((if (landscape) modifier.height(44.dp) else modifier.size(44.dp)).glass(22.dp).then(if (on) Modifier.indicator(true) else Modifier)
        .clip(CircleShape).press(onClick = onClick),
        contentAlignment = Alignment.Center) {
        LIcon(icon, size = 20.dp, tint = if (on) pal.primary else pal.foreground)
        if (badge > 0) Txt("$badge", Modifier.align(Alignment.TopEnd).offset(x = (-4).dp, y = 4.dp)
            .defaultMinSize(minWidth = 16.8.dp, minHeight = 16.8.dp).background(pal.primary, CircleShape).padding(horizontal = 4.dp),
            size = 10f, weight = 600, color = pal.primaryForeground, lineHeight = 12f, align = androidx.compose.ui.text.style.TextAlign.Center, mono = true)
    }
}

/** Fekvő módban függőleges személysáv, a szélein elhalványul. iOS: LandscapeRail. */
@Composable
@OptIn(ExperimentalFoundationApi::class)
fun LandscapeRail(content: LazyListScope.() -> Unit) {
    // Két kapszula (2 × 72 dp + köz) teljesen, halványítás nélkül látszik. Halványítás csak azon az oldalon van, amerre még görgethető
    // a lista, és az alsó 14 dp-s belső margóba esik (nem lóg bele a kapszulába); a túlgörgetés-effekt ki van kapcsolva.
    val state = rememberLazyListState()
    CompositionLocalProvider(LocalOverscrollConfiguration provides null) {
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = 190.dp)
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    val back = state.canScrollBackward; val fwd = state.canScrollForward
                    if (back || fwd) {
                        val f = (14.dp.toPx() / size.height).coerceIn(0f, 0.45f)
                        drawRect(Brush.verticalGradient(0f to (if (back) Color.Transparent else Color.Black), (if (back) f else 0f) to Color.Black,
                            (if (fwd) 1f - f else 1f) to Color.Black, 1f to (if (fwd) Color.Transparent else Color.Black)), blendMode = BlendMode.DstIn)
                    }
                },
            state = state,
            contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}
