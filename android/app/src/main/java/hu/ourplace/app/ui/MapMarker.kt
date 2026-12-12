// ══════════════════════════════════════════════════════════════════════════════
// MapMarker.kt — Térképjelölő
//
// Egy személy jelölője: profilkép vagy monogram, haladási irány, a saját jelölő mögött „folyékony” buborék, „Találjanak el” jelzés.
//
// Részei:
//   • LiquidBlob – a saját jelölő folyékony, cseppeket eresztő buboréka (a személy színével)
//   • ColorRing – hosszú nyomásra a jelölőből körbe kiugró színválasztó (koppintásra alkalmaz, majd visszaugrik)
//   • MapMarker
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

/**
 * Folyékony buborék (a „goo” effektus): hullámzó szélű folt + időnként kiváló és visszaolvadó cseppek. Android 12+ alatt
 * elmosás + átlátszóság-küszöb (metaball) olvasztja egybe a cseppeket a folttal, így „nyúlik”; régebbin egyszerű hullámzás.
 */
@Composable
private fun LiquidBlob(color: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "blob")
    val time by t.animateFloat(0f, 600f, infiniteRepeatable(tween(600_000, easing = LinearEasing), RepeatMode.Restart), label = "time")
    // Átlátszóság-küszöb az elmosás után: ahol a foltok összeérnek, egybeolvadnak (metaball)
    val gooMatrix = remember { android.graphics.ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 22f, -9f * 255f)) }
    Box(modifier.wrapContentSize(unbounded = true).requiredSize(124.dp).graphicsLayer { alpha = .55f }) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val blur = android.graphics.RenderEffect.createBlurEffect(5.dp.toPx(), 5.dp.toPx(), android.graphics.Shader.TileMode.DECAL)
                renderEffect = android.graphics.RenderEffect.createChainEffect(
                    android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(gooMatrix)), blur).asComposeRenderEffect()
            }
        }.drawBehind {
            val c = center; val r0 = 27.dp.toPx()
            // Hullámzó szél: több, eltérő sebességű szinusz az irány szerint
            val path = Path()
            val n = 56
            for (i in 0..n) {
                val a = (i % n) * (2 * Math.PI / n)
                val k = 1 + .055 * Math.sin(3 * a + 1.3 * time) + .04 * Math.sin(5 * a - .9 * time) + .03 * Math.sin(2 * a + 2.1 * time)
                val x = c.x + (r0 * k * Math.cos(a)).toFloat(); val y = c.y + (r0 * k * Math.sin(a)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            drawPath(path, color)
            // Cseppek: kiválnak, eltávolodnak, majd visszaolvadnak (eltérő ütemben, lassan vándorló irányban)
            for (d in 0 until 3) {
                val period = 5.5 + d * 1.7
                val ph = ((time + d * 2.3) % period) / period                  // 0..1
                if (ph > .55) continue                                         // a ciklus második felében nincs csepp
                val out = Math.sin(ph / .55 * Math.PI)                         // 0 → 1 → 0
                val ang = .35 * time * (if (d % 2 == 0) 1 else -1) + d * 2.1
                val dist = r0 + (6 + 16 * out).dp.toPx().toDouble()
                val rr = (3.2 + 2.2 * (1 - out) + d * .6).dp.toPx()
                drawCircle(color, rr, androidx.compose.ui.geometry.Offset(c.x + (dist * Math.cos(ang)).toFloat(), c.y + (dist * Math.sin(ang)).toFloat()))
            }
        })
    }
}

/**
 * Térképjelölő (a webes `.map-avatar`): 48 dp-s kör 3 dp-s személyszínű kerettel, profilképpel,
 * a saját jelölőn pulzáló gyűrűvel, mozgásirány esetén irányjelző nyíllal.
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
        // Minden jelölő (a sajátunk és a társaké is): „folyékony” buborék a jelölő mögött a személy színével – lassan hullámzik,
        // néha cseppet enged, ami kiszakad és visszaolvad (a pulzáló gyűrű helyett)
        LiquidBlob(color, Modifier.align(Alignment.Center))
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
