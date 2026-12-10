// ══════════════════════════════════════════════════════════════════════════════
// Brand.kt — Márkanév és jel a fejlécben
//
// Mint az AudioPull-ban: a név („OurPlace”) monospace-szel, az „O” és a „P” a téma márkaszínében, utána az ikon jele
// (teli, középen lyukas, témaszínű helyjelölő). Rejtett funkció: a névre duplán koppintva a színtémák sorra
// váltanak; az indítóikon az app háttérbe kerülésekor követi (MainActivity).
//
// Részei:
//   • Brand – név + jel (27 sp, mint az AudioPull-ban), dupla koppintás = következő színtéma
//   • FitWidth – ha nem fér el, arányosan kicsinyít (nem vág)
//   • BrandMark – a jel (az indítóikon előtere ugyanez: res/drawable/pp_fg_*.xml)
//   • Backdrop – a háttér: három témaszínű fény + szemcse (AudioPull)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import kotlin.random.Random
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import hu.ourplace.app.OurPlaceApp

// ───────── Név + jel ─────────
/**
 * A márkanév az AudioPull méretével (27 sp, monospace, félkövér) és jelével (22 × 27 dp). Ha a fejlécben nem fér el
 * (keskeny kijelző, vagy épp kinyílt a megosztás-kapszula), rugósan arányosan kisebbre skálázódik – nem vágódik le.
 */
@Composable
fun Brand(modifier: Modifier = Modifier) {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val view = LocalView.current
    val brand = pal.brand
    FitWidth(modifier) {
        Row(Modifier.pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { g.cycleTheme(); view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) })
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = brand)) { append("O") }; append("ur")
                withStyle(SpanStyle(color = brand)) { append("P") }; append("lace")
            }, color = pal.foreground, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 27.sp, lineHeight = 28.sp,
                maxLines = 1, softWrap = false)
            BrandMark(Modifier.size(width = 22.dp, height = 27.dp), brand)
        }
    }
}

/** A tartalmat teljes (természetes) méretben méri, és ha szélesebb a rendelkezésre álló helynél, balra igazítva arányosan kicsinyíti. */
@Composable
private fun FitWidth(modifier: Modifier, content: @Composable () -> Unit) {
    var target by remember { mutableFloatStateOf(1f) }
    val k by animateFloatAsState(target, spring(dampingRatio = .85f, stiffness = Spring.StiffnessMediumLow), label = "fit")
    Layout(content, modifier.graphicsLayer { scaleX = k; scaleY = k; transformOrigin = TransformOrigin(0f, .5f) }) { ms, c ->
        val p = ms.first().measure(c.copy(minWidth = 0, maxWidth = Constraints.Infinity))
        val fit = if (c.hasBoundedWidth && p.width > c.maxWidth) c.maxWidth.toFloat() / p.width else 1f
        if (fit != target) target = fit
        val w = if (c.hasBoundedWidth) minOf(p.width, c.maxWidth) else p.width
        layout(w, p.height) { p.placeRelative(0, 0) }
    }
}

// ───────── A jel ─────────
/**
 * A helyjelölő egy 44 × 54-es rácson: kör (középpont 22,22, sugár 22), a csúcs (22,54) érintővonalai, és középen
 * 9-es sugarú lyuk (páros-páratlan kitöltéssel). Alacsonyabb, mint a régi jel: a csúcs csak 10 egységre van a körtől.
 */
const val BRAND_PIN_PATH = "M22,54 L6.02,37.11 A22,22 0 1 1 37.98,37.11 Z M22,13 A9,9 0 1 0 22,31 A9,9 0 1 0 22,13 Z"

/**
 * Az ikon jele: teli, témaszínű helyjelölő, középen lyukkal (egyszerű, mint a RepoPush jele). Ugyanez a geometria
 * van az indítóikon és az értesítési ikon vektoraiban (res/drawable/pp_fg_*.xml, ic_stat.xml).
 */
@Composable
fun BrandMark(modifier: Modifier, color: Color) {
    val pin = remember { PathParser().parsePathString(BRAND_PIN_PATH).toPath().apply { fillType = PathFillType.EvenOdd } }
    Canvas(modifier) {
        val u = minOf(size.width / 44f, size.height / 54f)
        translate((size.width - 44f * u) / 2f, (size.height - 54f * u) / 2f) {
            scale(u, u, pivot = Offset.Zero) { drawPath(pin, color) }
        }
    }
}

/** A háttér: három lágy, témaszínű fény (jobbra fent, balra középen, lent) és 7%-os szemcse – az AudioPull-éval azonos. */
@Composable
fun Backdrop() {
    val p = pal
    val grain = remember {
        val n = 160; val rnd = Random(7)
        val px = IntArray(n * n) { (rnd.nextInt(0, 230) shl 24) or 0xFFFFFF }
        android.graphics.Bitmap.createBitmap(px, n, n, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val grainBrush = remember(grain) { ShaderBrush(ImageShader(grain, TileMode.Repeated, TileMode.Repeated)) }
    Box(Modifier.fillMaxSize().drawBehind {
        val d = density
        drawRect(Brush.radialGradient(listOf(p.glowA, Color.Transparent), Offset(size.width * .88f, -size.height * .08f), 560f * d))
        drawRect(Brush.radialGradient(listOf(p.glowB, Color.Transparent), Offset(-size.width * .12f, size.height * .38f), 520f * d))
        drawRect(Brush.radialGradient(listOf(p.glowC, Color.Transparent), Offset(size.width * .70f, size.height * 1.08f), 460f * d))
        drawRect(grainBrush, alpha = .07f)
    })
}
