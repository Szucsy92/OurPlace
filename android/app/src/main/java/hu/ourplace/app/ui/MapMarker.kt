// ══════════════════════════════════════════════════════════════════════════════
// MapMarker.kt — Térképjelölő
//
// Egy személy jelölője: profilkép vagy monogram, haladási irány, mögötte „folyékony” buborék.
//
// Részei:
//   • Folyékony buborék – LiquidBlob: alig hullámzó perem, ritkán kiváló és összemenő csepp (a keret színével);
//     dropScript: a cseppek véletlen, jelölőnként eltérő forgatókönyve
//   • Jelölő – MapMarker: kör alakú profilkép, keret, irányjelző nyíl
//   • Színválasztó – ColorRing: hosszú nyomásra a jelölőből körbe kiugró színek (koppintásra alkalmaz, majd visszaugrik)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput

// ───────── Folyékony buborék (a jelölő mögött) ─────────

/** A buborék időtengelye: ennyi másodpercenként kezdődik elölről (a cseppek forgatókönyve is erre szól). */
private const val BLOB_CYCLE_S = 600f

/**
 * Egy csepp a forgatókönyvben: mikor indul és meddig tart (mp), merre (radián), milyen messzire jut a peremen túl (dp),
 * mekkora (dp), és visz-e magával egy apró kísérő cseppet.
 */
private class Drop(val start: Float, val dur: Float, val ang: Float, val reach: Float, val size: Float, val twin: Boolean)

/**
 * A cseppek forgatókönyve egy ciklusra: ritkán (4–10 mp-enként) egyetlen csepp, véletlen irányba, eltérő mérettel és
 * távolsággal; minden harmadik körül egy apró kísérővel. Jelölőnként más (a seed a személyből jön), így nem egyszerre cseppennek.
 */
private fun dropScript(seed: Int): List<Drop> {
    val r = java.util.Random(seed.toLong())
    val out = ArrayList<Drop>()
    var t = 1.5f + r.nextFloat() * 4f
    while (t < BLOB_CYCLE_S - 4f) {
        out += Drop(t, 2.0f + r.nextFloat() * .8f, (r.nextFloat() * 2 * Math.PI).toFloat(), 6f + r.nextFloat() * 4f, 2.8f + r.nextFloat() * 1.6f, r.nextFloat() < .3f)
        t += 4f + r.nextFloat() * 6f
    }
    return out
}

/** Két irány különbsége (radián, -π..π). */
private fun angDiff(a: Double, b: Double): Double { var d = (a - b) % (2 * Math.PI); if (d > Math.PI) d -= 2 * Math.PI; if (d < -Math.PI) d += 2 * Math.PI; return d }

/**
 * Folyékony buborék a jelölő mögött, a jelölő keretének színével (nem halványabb nála).
 *  • A perem alig hullámzik (±1–2%), lassan, folyamatosan.
 *  • Néha (4–10 mp-enként, átlag ~7 mp) egy csepp: előbb a perem kidudorodik arra, aztán a csepp kinő, kiválik, kicsit
 *    (6–10 dp) kifelé úszik, megáll és összemegy, eltűnik – nem kering, nem tér vissza. Minden harmadik körül egy apró
 *    kísérő csepp is kiszakad mellette.
 *  • Android 12+: elmosás + átlátszóság-küszöb (metaball) – a kiváláskor a csepp „nyúlik”, mint a folyadék; régebbin egyszerű folt.
 */
@Composable
private fun LiquidBlob(color: androidx.compose.ui.graphics.Color, seed: Int, modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "blob")
    val time by t.animateFloat(0f, BLOB_CYCLE_S, infiniteRepeatable(tween((BLOB_CYCLE_S * 1000).toInt(), easing = LinearEasing), RepeatMode.Restart), label = "time")
    val script = remember(seed) { dropScript(seed) }
    // Átlátszóság-küszöb az elmosás után: ahol a foltok összeérnek, egybeolvadnak (metaball)
    val gooMatrix = remember { android.graphics.ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 22f, -9f * 255f)) }
    Box(modifier.wrapContentSize(unbounded = true).requiredSize(100.dp).graphicsLayer {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val blur = android.graphics.RenderEffect.createBlurEffect(4.dp.toPx(), 4.dp.toPx(), android.graphics.Shader.TileMode.DECAL)
            renderEffect = android.graphics.RenderEffect.createChainEffect(
                android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(gooMatrix)), blur).asComposeRenderEffect()
        }
    }.drawBehind {
        val c = center; val r0 = 26.dp.toPx()
        val drop = script.firstOrNull { time >= it.start && time < it.start + it.dur }
        val p = drop?.let { ((time - it.start) / it.dur).toDouble() } ?: 0.0
        // A perem kidudorodása a csepp irányában: a csepp indulásakor nő, a kiváláskor visszahúzódik
        val swell = if (drop == null) 0.0 else if (p < .25) Math.sin(p / .25 * Math.PI / 2) else maxOf(0.0, 1 - (p - .25) / .2)
        // Perem: kicsi, lassú, folyamatos hullámzás (eltérő sebességű szinuszok) + a kidudorodás
        val path = Path()
        val n = 64
        for (i in 0..n) {
            val a = (i % n) * (2 * Math.PI / n)
            var k = 1 + .016 * Math.sin(3 * a + .6 * time) + .011 * Math.sin(5 * a - .45 * time) + .007 * Math.sin(2 * a + .9 * time)
            if (drop != null) { val d = angDiff(a, drop.ang.toDouble()); k += .075 * swell * Math.exp(-(d * d) / (.28 * .28)) }
            val x = c.x + (r0 * k * Math.cos(a)).toFloat(); val y = c.y + (r0 * k * Math.sin(a)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        drawPath(path, color)
        if (drop != null) {
            // A csepp: kinő a peremből, kiválik (a nyaka elszakad), lassulva kifelé úszik, majd megáll és összemegy
            val out = 1 - Math.pow(1 - minOf(1.0, p / .65), 3.0)
            val dist = r0 + (drop.reach * out).dp.toPx()
            val scale = if (p < .2) .6 + .4 * p / .2 else if (p < .55) 1.0 else Math.pow(maxOf(0.0, 1 - (p - .55) / .45), .8)
            val rr = (drop.size * scale).dp.toPx().toFloat()
            val a = drop.ang.toDouble()
            if (rr > .3f) drawCircle(color, rr, androidx.compose.ui.geometry.Offset(c.x + (dist * Math.cos(a)).toFloat(), c.y + (dist * Math.sin(a)).toFloat()))
            // Kísérő: a csepp nyomában szakad ki, kicsit oldalra, kisebb és hamarabb elfogy
            if (drop.twin && p > .3) {
                val q = (p - .3) / .7
                val a2 = a + .3
                val d2 = r0 + (drop.reach * .6 * (1 - Math.pow(1 - minOf(1.0, q / .6), 2.0))).dp.toPx()
                val r2 = (drop.size * .42 * Math.pow(maxOf(0.0, 1 - q), .8)).dp.toPx().toFloat()
                if (r2 > .3f) drawCircle(color, r2, androidx.compose.ui.geometry.Offset(c.x + (d2 * Math.cos(a2)).toFloat(), c.y + (d2 * Math.sin(a2)).toFloat()))
            }
        }
    })
}

// ───────── Jelölő ─────────

/**
 * Térképjelölő (a webes `.map-avatar`): 48 dp-s kör 3 dp-s személyszínű kerettel, profilképpel, mögötte folyékony
 * buborékkal, mozgásirány esetén irányjelző nyíllal. Koppintás: info buborék; hosszú nyomás: színválasztó kör.
 *
 * Compose-rétegként él a térkép fölött (nem GL-szimbólum), ezért:
 *  - ugyanabban a képkockában mozog a kamerával, nem vibrál és nem késik zoomnál;
 *  - a kép színe nem változik (nincs GL-es újramintázás / előszorzott alfa).
 * A pozíciót és a forgatást csak a graphicsLayer/rajzolás olvassa, így mozgás közben nincs rekomponálás.
 */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun MapMarker(p: MapPerson, s: MState, onLongPress: () -> Unit = {}, onClick: () -> Unit) {
    val pl = pal
    val bmp = remember(p.avatar) { decodeDataUrl(p.avatar) }
    val color = remember(p.color) { parseColor(p.color) }
    Box(Modifier.size(74.dp).graphicsLayer {
        // 74 dp = 48 dp jelölő + 13 dp mindkét oldalon (a webes .heading-arrow inset: -13px)
        translationX = s.sx - size.width / 2f
        translationY = s.sy - size.height / 2f
        alpha = if (s.sx <= HIDDEN + 1f) 0f else 1f
    }) {
        // Irányjelző nyíl (a jelölő közepe körül forog)
        Box(Modifier.fillMaxSize().graphicsLayer { rotationZ = if (s.rot.isNaN()) 0f else s.rot; alpha = if (s.rot.isNaN()) 0f else 1f }
            .drawBehind {
                val w = 5.dp.toPx(); val h = 9.dp.toPx(); val cx = size.width / 2f
                drawPath(Path().apply { moveTo(cx, 0f); lineTo(cx + w, h); lineTo(cx - w, h); close() }, color)
            })
        // Folyékony buborék a jelölő mögött (minden jelölőn, a keret színével)
        LiquidBlob(color, p.id.hashCode(), Modifier.align(Alignment.Center))
        // Maga a jelölő
        Box(Modifier.align(Alignment.Center).size(48.dp)
            .drawBehind { drawCircle(pl.tint.copy(alpha = .12f), radius = size.minDimension / 2f + 0.5.dp.toPx(), style = Stroke(1.dp.toPx())) }
            .shadow(9.dp, CircleShape, ambientColor = pl.shade.copy(alpha = .6f), spotColor = pl.shade.copy(alpha = .6f))
            .clip(CircleShape).background(pl.glassStrong, CircleShape).border(3.dp, color, CircleShape)
            .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onLongClick = onLongPress, onClick = onClick)
            .padding(6.dp),
            contentAlignment = Alignment.Center) {
            if (bmp != null) androidx.compose.foundation.Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize().clip(CircleShape), contentScale = ContentScale.Crop)
            else Txt((p.name.ifBlank { "?" }).take(1).uppercase(), size = 18.4f, weight = 600)
        }
    }
}

// ───────── Színválasztó kör ─────────

/** Túllövéses kifutás (easeOutBack): a színek kicsit túlszaladnak, majd visszarugóznak a helyükre. */
private fun easeOutBack(x: Float): Float { val c1 = 1.70158f; val c3 = c1 + 1f; val t = x - 1f; return 1f + c3 * t * t * t + c1 * t * t }

/**
 * Színválasztó kör a jelölő körül (hosszú nyomásra): a színek egymás után kiugranak a buborékból körbe, koppintásra a szín
 * azonnal érvényes, és a korongok visszaugranak a buborékba. Bárhová érintve a kör bezárul. A kör a jelölővel együtt mozog;
 * képernyőszélen a kör közepe beljebb tolódik, hogy minden szín látsszon.
 */
@Composable
internal fun ColorRing(p: MapPerson, s: MState, open: Boolean, onPick: (String) -> Unit, onClosed: () -> Unit) {
    val opts = hu.ourplace.app.domain.PERSON_COLOR_OPTIONS
    val prog = remember { androidx.compose.animation.core.Animatable(0f) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    androidx.compose.runtime.LaunchedEffect(open) {
        if (open) prog.animateTo(1f, tween(560, easing = LinearEasing))
        else { prog.animateTo(0f, tween(400, easing = LinearEasing)); onClosed() }
    }
    var box by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val n = opts.size; val stagger = .07f; val span = 1f + stagger * (n - 1)
    Box(Modifier.fillMaxSize().onSizeChanged { box = it }) {
        // Bárhová érintve bezárul; külön réteg a korongok alatt, így a korong a saját koppintását kapja
        Box(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) { val e = awaitPointerEvent(); if (e.changes.any { it.pressed && !it.previousPressed }) onPick("") } }
        })
        for ((i, o) in opts.withIndex()) {
            val c = remember(o.value) { parseColor(o.value) }
            val active = o.value.equals(p.color, true)
            Box(Modifier.size(38.dp).graphicsLayer {
                // Egyenként: a sorrendben későbbiek kicsit később indulnak (és bezáráskor korábban érnek vissza)
                val local = ((prog.value * span) - i * stagger).coerceIn(0f, 1f)
                val e = easeOutBack(local)
                val r = 74.dp.toPx(); val pad = r + 24.dp.toPx()
                val cx = if (box.width > 0) s.sx.coerceIn(pad, box.width - pad) else s.sx
                val cy = if (box.height > 0) s.sy.coerceIn(pad, box.height - pad) else s.sy
                val ang = -Math.PI / 2 + i * 2 * Math.PI / n
                translationX = cx + (r * e * Math.cos(ang)).toFloat() - size.width / 2f
                translationY = cy + (r * e * Math.sin(ang)).toFloat() - size.height / 2f
                val sc = local.coerceAtMost(1f).let { if (it < .02f) 0f else .35f + .65f * e.coerceAtMost(1.15f) }
                scaleX = sc; scaleY = sc; alpha = if (local <= 0f || s.sx <= HIDDEN + 1f) 0f else 1f
            }.shadow(6.dp, CircleShape).clip(CircleShape).background(c, CircleShape)
                .border(if (active) 3.dp else 1.5.dp, if (active) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.White.copy(alpha = .55f), CircleShape)
                .clickable(enabled = open) { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); onPick(o.value) },
                contentAlignment = Alignment.Center) {
                if (active) LIcon("check", size = 18.dp, tint = androidx.compose.ui.graphics.Color.Black.copy(alpha = .7f))
            }
        }
    }
}
