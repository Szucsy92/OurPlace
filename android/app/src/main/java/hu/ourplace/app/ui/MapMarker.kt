// ══════════════════════════════════════════════════════════════════════════════
// MapMarker.kt — Térképjelölő
//
// Egy személy jelölője: profilkép vagy monogram, haladási irány, mögötte „folyékony” buborék.
//
// Részei:
//   • Folyékony buborék – LiquidBlob: körben vékonyan kilógó, fodrozódó perem; ~2,7 mp-enként kiváló, kiúszó és
//     összemenő csepp; tömör, a keretnél világosabb tónus lágy fényfolttal (így a keret kiválik belőle);
//     dropScript: a cseppek jelölőnként eltérő forgatókönyve; gooRadius: a csepp rajzolt mérete, hogy az elmosás +
//     küszöb után is látható legyen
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawWithCache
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

/** A térképjelölő átmérője (dp). Ebből számol minden méret: a doboz, a buborék, a monogram, a buborék távolsága. */
const val MARKER_DP = 50f
/** A jelölő doboza (dp): a jelölő + 13 dp mindkét oldalon az irányjelző nyílnak (a webes .heading-arrow inset: -13px). */
private const val MARKER_BOX_DP = MARKER_DP + 26f
/** A buborék alapsugara (dp): a jelölő mögül körben ~2–4,5 dp-s (átlag ~3,5 dp), hullámzó perem látszik ki. */
private const val BLOB_R0_DP = MARKER_DP / 2f + 2.9f

/** Az elmosás sugara (dp) a metaball-hatáshoz (Android 12+). */
private const val BLOB_BLUR_DP = 4f

/** A csepp élettartamának ez a pontja a kiválás: innen indul a peremen két irányba egy-egy fodor. */
private const val DETACH_AT = .38

/** Perem-hullám körfrekvenciája úgy, hogy a ciklus végén pontosan körbeérjen (nincs ugrás 10 percenként). */
private fun cyc(k: Int) = 2 * Math.PI * k / BLOB_CYCLE_S

/** A perem három hulláma (rad/mp): lassú, közepes és apró fodor. */
private val W3 = cyc(105); private val W5 = cyc(76); private val W8 = cyc(162)

/**
 * Egy csepp a forgatókönyvben: mikor indul és meddig tart (mp), merre (radián), milyen messzire jut a peremen túl (dp),
 * mekkora a látható sugara (dp), és visz-e magával egy apró kísérő cseppet.
 */
private class Drop(val start: Float, val dur: Float, val ang: Float, val reach: Float, val size: Float, val twin: Boolean)

/**
 * A cseppek forgatókönyve egy ciklusra: átlag ~2,7 mp-enként (1,3–4,1 mp) egy csepp, mindig máshová (az előzőtől
 * legalább 60°-ra), eltérő mérettel és távolsággal; minden harmadik körül egy apró kísérővel. Néha kettő is úton van
 * egyszerre. Jelölőnként más (a seed a személyből jön), így nem egyszerre cseppennek.
 */
private fun dropScript(seed: Int): List<Drop> {
    val r = java.util.Random(seed.toLong())
    val out = ArrayList<Drop>()
    var t = .4f + r.nextFloat() * 1.5f
    var ang = r.nextFloat() * 2 * Math.PI.toFloat()
    while (t < BLOB_CYCLE_S - 5f) {
        out += Drop(t, 2.4f + r.nextFloat() * .9f, ang, 6f + r.nextFloat() * 5f, 2.8f + r.nextFloat() * 1.3f, r.nextFloat() < .3f)
        ang = ((ang + Math.PI / 3 + r.nextFloat() * 4 * Math.PI / 3) % (2 * Math.PI)).toFloat()
        t += 1.3f + r.nextFloat() * 2.8f
    }
    return out
}

/** Két irány különbsége (radián, -π..π). */
private fun angDiff(a: Double, b: Double): Double { var d = (a - b) % (2 * Math.PI); if (d > Math.PI) d -= 2 * Math.PI; if (d < -Math.PI) d += 2 * Math.PI; return d }

/** A perem kidudorodása a csepp irányában (p = a csepp életének aránya): nő, a kiváláskor visszacsapódik, kicsit be is horpad, majd kisimul. */
private fun bulge(p: Double): Double = when {
    p < .25 -> Math.sin(p / .25 * Math.PI / 2)
    p < .45 -> 1 - (p - .25) / .2 * 1.25
    p < .75 -> -.25 * (1 - (p - .45) / .3)
    else -> 0.0
}

/** Smoothstep (0..1): lassan indul, középen gyors, lassan áll meg. */
private fun smooth(u: Double): Double { val x = u.coerceIn(0.0, 1.0); return x * x * (3 - 2 * x) }

/** Látható sugár → rajzolt sugár táblázata (az elmosás szigmájában), az elmosás + átlátszóság-küszöb mért viselkedéséből. */
private val GOO_V = floatArrayOf(0f, .25f, .5f, .75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f, 4f)
private val GOO_R = floatArrayOf(1.05f, 1.08f, 1.129f, 1.215f, 1.336f, 1.49f, 1.67f, 2.082f, 2.53f, 2.995f, 3.95f)

/**
 * Mekkora kört kell rajzolni, hogy az elmosás és a küszöb után [v] sugarú csepp látsszon ([sigma] az elmosás szigmája,
 * ugyanabban a mértékegységben). A kis köröket a küszöb különben teljesen elnyelné, és összemenéskor „kipukkannának”.
 */
private fun gooRadius(v: Float, sigma: Float): Float {
    if (v <= 0f) return 0f
    if (sigma <= 0f) return v
    val x = v / sigma
    if (x >= 4f) return (x - .05f) * sigma
    var i = 1
    while (x > GOO_V[i]) i++
    val f = (x - GOO_V[i - 1]) / (GOO_V[i] - GOO_V[i - 1])
    return (GOO_R[i - 1] + (GOO_R[i] - GOO_R[i - 1]) * f) * sigma
}

/**
 * Folyékony buborék a jelölő mögött, a jelölő keretének színéből (tömör, nem áttetsző).
 *  • Folyadék-tónus: a jelölő mellett 18%-kal, kifelé 40%-ig világosabb a keretnél – így a keret kiválik, a buborék nem
 *    olvad bele vastag keretként; a bal felső részén lágy fényfolt ad mélységet (a cseppeken is).
 *  • Fodrozódás: a jelölő mögül körben kilógó perem folyamatosan hullámzik (három, eltérő sebességgel körbefutó hullám,
 *    együtt legfeljebb ~±1,1 dp) – vékony, de látható fodrozódás, nem leng ki nagyot.
 *  • Csepegés: átlag ~2,7 mp-enként egy csepp. Előbb a perem kidudorodik arra, a csepp kitüremkedik, nyakat húz és
 *    leválik; ekkor a perem visszacsapódik, és a leválás helyéről két apró fodor fut szét a peremen. A csepp 6–11 dp-re
 *    kiúszik, megáll, és simán összemegy, eltűnik – nem kering, nem tér vissza. Minden harmadik mellől egy apró
 *    kísérő is kiszakad.
 *  • Android 12+: elmosás + átlátszóság-küszöb (metaball) – a kiváláskor a csepp „nyúlik”, mint a folyadék; régebbin egyszerű foltok.
 */
@Composable
private fun LiquidBlob(color: androidx.compose.ui.graphics.Color, seed: Int, modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "blob")
    val time by t.animateFloat(0f, BLOB_CYCLE_S, infiniteRepeatable(tween((BLOB_CYCLE_S * 1000).toInt(), easing = LinearEasing), RepeatMode.Restart), label = "time")
    val script = remember(seed) { dropScript(seed) }
    // Jelölőnként más hullámfázis, hogy két egymás melletti buborék ne mozogjon együtt
    val phase = remember(seed) { (seed.toLong() and 0xffff).toDouble() / 0xffff * 2 * Math.PI }
    val path = remember { Path() }
    val active = remember { ArrayList<Drop>(4) }
    val goo = android.os.Build.VERSION.SDK_INT >= 31
    // Folyadék-színek: a keret színének világosabb, tömör árnyalatai (belül / kívül)
    val inner = remember(color) { androidx.compose.ui.graphics.lerp(color, androidx.compose.ui.graphics.Color.White, .18f) }
    val outer = remember(color) { androidx.compose.ui.graphics.lerp(color, androidx.compose.ui.graphics.Color.White, .40f) }
    // Átlátszóság-küszöb az elmosás után: ahol a foltok összeérnek, egybeolvadnak (metaball)
    val gooMatrix = remember { android.graphics.ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 22f, -9f * 255f)) }
    Box(modifier.wrapContentSize(unbounded = true).requiredSize(120.dp).graphicsLayer {
        // Saját réteg: a fényfolt (SrcAtop) csak a buborékra és a cseppekre kerüljön, Android 12 alatt is
        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
        if (goo) {
            val blur = android.graphics.RenderEffect.createBlurEffect(BLOB_BLUR_DP.dp.toPx(), BLOB_BLUR_DP.dp.toPx(), android.graphics.Shader.TileMode.DECAL)
            renderEffect = android.graphics.RenderEffect.createChainEffect(
                android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(gooMatrix)), blur).asComposeRenderEffect()
        }
    }.drawWithCache {
        val c = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height / 2f); val dpPx = 1.dp.toPx(); val r0 = BLOB_R0_DP * dpPx
        // Tónus: a jelölő sugaráig (alatta) a belső árnyalat, onnan 8 dp-en át fokozatosan a külső, azon túl (cseppek) a külső
        val rIn = MARKER_DP / 2f; val rOut = rIn + 8f
        val body = androidx.compose.ui.graphics.Brush.radialGradient(0f to inner, (rIn / rOut) to inner, 1f to outer, center = c, radius = rOut * dpPx)
        // Fény: lágy fehéres folt a bal felső részen (Gauss-szerű lecsengés, σ ≈ 9 dp)
        val sheenAt = androidx.compose.ui.geometry.Offset(c.x - 14 * dpPx, c.y - 18 * dpPx)
        val sheenR = 22.5f * dpPx
        val sheen = androidx.compose.ui.graphics.Brush.radialGradient(0f to androidx.compose.ui.graphics.Color.White.copy(alpha = .25f), .4f to androidx.compose.ui.graphics.Color.White.copy(alpha = .15f),
            .8f to androidx.compose.ui.graphics.Color.White.copy(alpha = .034f), 1f to androidx.compose.ui.graphics.Color.Transparent, center = sheenAt, radius = sheenR)
        onDrawBehind {
            val tm = time.toDouble()
            // Az elmosás szigmája px-ben, ahogy az Android a sugárból számolja (0,57735·r + 0,5)
            val sigma = if (goo) .57735f * BLOB_BLUR_DP * dpPx + .5f else 0f
            // Épp úton lévő cseppek (a forgatókönyv időrendben van, egyszerre legfeljebb 2–3)
            active.clear()
            for (d in script) { if (d.start > time) break; if (time < d.start + d.dur) active += d }
            // Perem: három körbefutó hullám + a cseppek kidudorodása + a kiváláskor szétfutó fodrok
            path.reset()
            val n = 96
            for (i in 0 until n) {
                val a = i * (2 * Math.PI / n)
                var k = 1 + .021 * Math.sin(3 * a + W3 * tm + phase) + .014 * Math.sin(5 * a - W5 * tm + 1.7 + phase) + .0065 * Math.sin(8 * a + W8 * tm + .4 + phase)
                for (d in active) {
                    val p = (time - d.start) / d.dur.toDouble()
                    val da = angDiff(a, d.ang.toDouble())
                    k += .085 * bulge(p) * Math.exp(-(da * da) / (.30 * .30))
                    val tau = (p - DETACH_AT) * d.dur
                    if (tau > 0) {
                        val amp = .022 * Math.exp(-tau) * minOf(1.0, tau / .15)
                        val d1 = angDiff(a, d.ang + 1.6 * tau); val d2 = angDiff(a, d.ang - 1.6 * tau)
                        k += amp * (Math.exp(-(d1 * d1) / (.35 * .35)) + Math.exp(-(d2 * d2) / (.35 * .35)))
                    }
                }
                val x = c.x + (r0 * k * Math.cos(a)).toFloat(); val y = c.y + (r0 * k * Math.sin(a)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            drawPath(path, body)
            for (d in active) {
                val p = (time - d.start) / d.dur.toDouble()
                val a = d.ang.toDouble()
                // A csepp: a perem alól kitüremkedik, nyakat húz, leválik, kiúszik és megáll (smoothstep), majd összemegy
                val off = -.6 * d.size + (d.reach + .6 * d.size) * smooth(p / .72)
                val v = d.size * when { p < .3 -> .55 + .45 * p / .3; p < .55 -> 1.0; else -> Math.pow(maxOf(0.0, 1 - (p - .55) / .45), .7) }
                val rr = gooRadius((v * dpPx).toFloat(), sigma)
                val dist = r0 + off * dpPx
                if (rr > .3f) drawCircle(body, rr, androidx.compose.ui.geometry.Offset(c.x + (dist * Math.cos(a)).toFloat(), c.y + (dist * Math.sin(a)).toFloat()))
                // Kísérő: a csepp nyomában szakad ki, kicsit oldalra, feleakkora, és hamar elfogy
                if (d.twin && p > .32) {
                    val q = (p - .32) / .68
                    val a2 = a + .32
                    val off2 = -.3 * d.size + (d.reach * .55 + .3 * d.size) * smooth(q / .6)
                    val v2 = d.size * .5 * (if (q < .2) q / .2 else Math.pow(maxOf(0.0, 1 - (q - .2) / .8), .7))
                    val r2 = gooRadius((v2 * dpPx).toFloat(), sigma)
                    val dist2 = r0 + off2 * dpPx
                    if (r2 > .3f) drawCircle(body, r2, androidx.compose.ui.geometry.Offset(c.x + (dist2 * Math.cos(a2)).toFloat(), c.y + (dist2 * Math.sin(a2)).toFloat()))
                }
            }
            // Fényfolt a már megrajzolt buborékra és cseppekre (SrcAtop: a peremen túl nem rajzol, az alakot nem változtatja)
            drawCircle(sheen, sheenR, sheenAt, blendMode = androidx.compose.ui.graphics.BlendMode.SrcAtop)
        }
    })
}

// ───────── Jelölő ─────────

/**
 * Térképjelölő (a webes `.map-avatar`): [MARKER_DP] (50) dp-s kör 3 dp-s személyszínű kerettel, profilképpel, mögötte folyékony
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
    Box(Modifier.size(MARKER_BOX_DP.dp).graphicsLayer {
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
        Box(Modifier.align(Alignment.Center).size(MARKER_DP.dp)
            .drawBehind { drawCircle(pl.tint.copy(alpha = .12f), radius = size.minDimension / 2f + 0.5.dp.toPx(), style = Stroke(1.dp.toPx())) }
            .shadow(9.dp, CircleShape, ambientColor = pl.shade.copy(alpha = .6f), spotColor = pl.shade.copy(alpha = .6f))
            .clip(CircleShape).background(pl.glassStrong, CircleShape).border(3.dp, color, CircleShape).edgeFade()
            .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onLongClick = onLongPress, onClick = onClick)
            .padding(if (bmp != null) 0.dp else 6.dp),   // a profilkép a keretig ér (nincs kitöltő gyűrű; a keret rárajzolódik)
            contentAlignment = Alignment.Center) {
            if (bmp != null) androidx.compose.foundation.Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize().clip(CircleShape), contentScale = ContentScale.Crop)
            else ShieldLetter((p.name.ifBlank { "?" }).take(1).uppercase(), color, MARKER_DP / 54f)   // kiemelt betű, a jelölőhöz arányítva (54 dp-hez 1)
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
                val r = 80.dp.toPx(); val pad = r + 24.dp.toPx()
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

/**
 * Befelé halványodó árnyék a kör alakú avatar szélén (profilkép és monogram is): a kép nem ér véget hirtelen a színes
 * keretnél, és térhatású, mélyített hatást ad. A keret ([border]) UTÁN kell láncolni, így az árnyék a keret alá kerül.
 */
fun Modifier.edgeFade(): Modifier = this.drawWithContent {
    drawContent()
    val r = size.minDimension / 2f
    drawCircle(androidx.compose.ui.graphics.Brush.radialGradient(0f to androidx.compose.ui.graphics.Color.Transparent, .55f to androidx.compose.ui.graphics.Color.Transparent,
        .82f to androidx.compose.ui.graphics.Color.Black.copy(alpha = .22f), .94f to androidx.compose.ui.graphics.Color.Black.copy(alpha = .62f),
        1f to androidx.compose.ui.graphics.Color.Black.copy(alpha = .92f),
        center = center, radius = r), radius = r, center = center)
}
