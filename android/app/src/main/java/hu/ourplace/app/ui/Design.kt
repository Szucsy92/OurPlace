// ══════════════════════════════════════════════════════════════════════════════
// Design.kt — Design-rendszer
//
// Téma, betűk, ikonok, üvegfelületek, gombok, beviteli elemek, görgetés, ablak és animációk – minden képernyő
// ezekből épül. A stílus az AudioPull / RepoPush-é: matt üvegkártyák, témaszínű kiemelés, és minden megnyomható elem
// lenyomva kicsit besüpped, kivilágosodik és rövid rezgést ad (press()).
//
// Részei:
//   • Téma
//   • Üveg-felületek
//   • Lenyomás-visszajelzés (press)
//   • Gombok, folyamatjelző
//   • Beviteli elemek
//   • Rugalmas görgetés
//   • Ablak (GlassDialog), fejlécek, harmónika, nézetváltás
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.content.Context
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

// ───────── Téma ─────────
val LocalPalette = staticCompositionLocalOf { DarkPalette }
class Fonts(val body: FontFamily, val display: FontFamily)
val LocalFonts = staticCompositionLocalOf { Fonts(FontFamily.Default, FontFamily.Default) }
val pal: Palette @Composable get() = LocalPalette.current

fun parseColor(hex: String): Color = Color(android.graphics.Color.parseColor(hex))

/** A téma jelzőszíne: kijelölés, aktív kapszula, saját jelölő pulzálása. */
val SignalGreen: Color @Composable get() = pal.signal

/** Fekvő mód (a webes `@media (orientation: landscape) and (max-height: 600px)`) és keskeny képernyő (`max-width: 430px`). */
@Composable
fun isLandscapeLayout(): Boolean { val c = LocalConfiguration.current; return c.orientation == Configuration.ORIENTATION_LANDSCAPE && c.screenHeightDp <= 600 }
@Composable
fun isNarrow(): Boolean = LocalConfiguration.current.screenWidthDp <= 430


const val ANIM_MS = 240   // minden harmónika/ablak/fül ugyanazzal az ütemmel mozog (a webes useSmoothHeight: 240 ms)
val AnimEasing = FastOutSlowInEasing
fun <T> harmonika() = tween<T>(ANIM_MS, easing = AnimEasing)

/** Mint a RepoPush: a rendszer sans-serif betűje, a márkanév és a címkék monospace-szel (Txt(mono = true)). */
@Suppress("UNUSED_PARAMETER")
fun loadFonts(ctx: Context): Fonts = Fonts(FontFamily.Default, FontFamily.Default)

@Composable
fun Txt(text: String, modifier: Modifier = Modifier, size: Float = 14f, weight: Int = 400, color: Color = pal.foreground, display: Boolean = false,
        maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null, lineHeight: Float? = null, letterSpacing: Float? = null, underline: Boolean = false,
        mono: Boolean = false) {
    val f = LocalFonts.current
    Text(text, modifier, color = color, fontSize = size.sp, fontWeight = FontWeight(weight), fontFamily = if (mono) FontFamily.Monospace else if (display) f.display else f.body, maxLines = maxLines,
        overflow = TextOverflow.Ellipsis, textAlign = align, lineHeight = (lineHeight ?: (size * 1.43f)).sp,
        letterSpacing = (letterSpacing ?: 0f).sp, textDecoration = if (underline) androidx.compose.ui.text.style.TextDecoration.Underline else null)
}

/** Lucide ikon (a CI generálja az eredeti lucide-react készletből); hiányzó ikon helyén üres hely marad. */
@Composable
fun LIcon(name: String, modifier: Modifier = Modifier, size: Dp = 16.dp, tint: Color = pal.foreground) {
    val ctx = LocalContext.current
    val id = remember(name) { ctx.resources.getIdentifier("ic_" + name.replace('-', '_'), "drawable", ctx.packageName) }
    if (id == 0) Spacer(modifier.size(size)) else androidx.compose.material3.Icon(painterResource(id), null, modifier.size(size), tint)
}

// ───────── Üveg-felületek ─────────
val Radius = 16.dp
val Radius2xl = 24.dp

/** Matt üveg (.glass): áttetsző felület, vékony él, lágy árnyék. */
@Composable
fun Modifier.glass(radius: Dp = 20.dp, bg: Color = pal.glassBg, shape: Shape = RoundedCornerShape(radius)): Modifier =
    this.shadow(10.dp, shape, ambientColor = pal.shade.copy(alpha = .45f), spotColor = pal.shade.copy(alpha = .45f)).clip(shape).background(bg, shape).topHighlight(.08f)
        .border(1.dp, pal.glassEdge, shape)

/** A webes `inset 0 1px 0 white/8%`: vékony fényes él a felület tetején. */
@Composable
fun Modifier.topHighlight(alpha: Float): Modifier {
    val c = pal.tint.copy(alpha = alpha)
    return this.drawWithContent {
        drawContent()
        drawLine(Brush.horizontalGradient(0f to Color.Transparent, 0.12f to c, 0.88f to c, 1f to Color.Transparent), androidx.compose.ui.geometry.Offset(0f, 0.5f.dp.toPx()), androidx.compose.ui.geometry.Offset(size.width, 0.5f.dp.toPx()), 1.dp.toPx())
    }
}

/** Szaggatott keret (a webes `border-style: dashed`: Meghívó kapszula, plusz-avatár). */
fun Modifier.dashedBorder(color: Color, width: Dp = 1.dp, radius: Dp? = null): Modifier = this.drawWithContent {
    drawContent()
    val w = width.toPx(); val r = (radius?.toPx() ?: (size.height / 2))
    drawRoundRect(color, androidx.compose.ui.geometry.Offset(w / 2, w / 2), androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
        androidx.compose.ui.geometry.CornerRadius(r), style = androidx.compose.ui.graphics.drawscope.Stroke(w, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3 * w, 3 * w))))
}

/** .glass-inset: halvány, besüllyesztett kártya. */
@Composable
fun Modifier.glassInset(radius: Dp = Radius2xl): Modifier {
    val s = RoundedCornerShape(radius)
    return this.clip(s).background(pal.glassInset, s).topHighlight(.05f).border(1.dp, pal.tint.copy(alpha = .07f), s)
}

/** Vékony folyamatjelző (OTA-letöltés): a kitöltés a téma elsődleges színében, lágyan követi az értéket. */
@Composable
fun ProgressLine(value: Float, modifier: Modifier = Modifier) {
    val v by animateFloatAsState(value.coerceIn(0f, 1f), tween(250), label = "pl")
    Box(modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(pal.glassInset, CircleShape)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(v).background(pal.primary, CircleShape))
    }
}

@Composable
fun StatusDot(state: String, modifier: Modifier = Modifier) {
    val color = when (state) { "on" -> pal.live; "wait" -> pal.warn; "warn" -> pal.destructive; else -> pal.mutedForeground.copy(alpha = .6f) }
    val pulse = state in listOf("on", "wait", "warn")
    val t = rememberInfiniteTransition(label = "dot")
    val k by t.animateFloat(1f, 2.2f, infiniteRepeatable(tween(1600, easing = LinearOutSlowInEasing)), label = "k")
    Box(modifier.padding(horizontal = 2.dp).size(8.dp)) {
        if (pulse) Box(Modifier.fillMaxSize().scale(k).alpha((0.7f * (1 - (k - 1f) / 1.2f)).coerceIn(0f, .7f)).background(color, CircleShape))
        Box(Modifier.fillMaxSize().background(color, CircleShape))
    }
}

/** Jelző: aktív = zöld derengés. */
@Composable
fun Modifier.indicator(on: Boolean, shape: Shape = CircleShape, base: Color = Color.Transparent): Modifier {
    val c = pal.primary
    // árnyék nélkül: görgethető (külön rétegben rajzolt) tartalomban az árnyék sötét téglalapként jelent meg
    return if (on) this.background(c.copy(alpha = .16f), shape).border(1.dp, c.copy(alpha = .6f), shape)
    else this.alpha(.72f).background(base, shape)
}

// ───────── Lenyomás-visszajelzés ─────────
enum class Haptic { Light, Medium }

/** Mint a RepoPush-ban: lenyomva 95,5%-ra süpped, világosabb lesz, és rövid rezgést ad (fő műveletnél erősebbet). */
fun Modifier.press(enabled: Boolean = true, haptic: Haptic = Haptic.Light, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val down = pressed && enabled
    val k by animateFloatAsState(if (down) .955f else 1f, tween(120), label = "press")
    val view = LocalView.current
    LaunchedEffect(down) {
        if (down) view.performHapticFeedback(if (haptic == Haptic.Medium) android.view.HapticFeedbackConstants.VIRTUAL_KEY else android.view.HapticFeedbackConstants.KEYBOARD_TAP)
    }
    this.graphicsLayer { scaleX = k; scaleY = k }
        .drawWithContent { drawContent(); if (down) drawRect(Color.White.copy(alpha = .16f)) }
        .clickable(src, null, enabled = enabled, onClick = onClick)
}

// ───────── Gombok (shadcn) ─────────
enum class Variant { Default, Outline, Ghost, Destructive }

@Composable
fun PPButton(onClick: () -> Unit, modifier: Modifier = Modifier, variant: Variant = Variant.Default, small: Boolean = false, enabled: Boolean = true,
             height: Dp? = null, content: @Composable RowScope.(Color) -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val h = height ?: if (small) 32.dp else 36.dp
    val fg = when (variant) { Variant.Default -> pal.primaryForeground; Variant.Destructive -> Color(0xFFFCFCFE); else -> pal.foreground }
    val bg = when (variant) { Variant.Default -> pal.primary; Variant.Destructive -> pal.destructive
        Variant.Outline -> pal.tint.copy(alpha = .05f); Variant.Ghost -> Color.Transparent }
    val mod = modifier.heightIn(min = h).alpha(if (enabled) 1f else .5f).clip(shape).background(bg, shape)
        .let { if (variant == Variant.Outline) it.border(1.dp, pal.tint.copy(alpha = .12f), shape) else it }
        .press(enabled, if (variant == Variant.Default) Haptic.Medium else Haptic.Light, onClick).padding(horizontal = if (small) 12.dp else 16.dp)
    Row(mod, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) { content(fg) }
}

@Composable
fun BtnText(text: String, color: Color, small: Boolean = false) = Txt(text, size = if (small) 12f else 14f, weight = 500, color = color, maxLines = 1)

@Composable
fun TextBtn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, variant: Variant = Variant.Default, small: Boolean = false, enabled: Boolean = true, icon: String? = null) =
    PPButton(onClick, modifier, variant, small, enabled) { c ->
        if (icon != null) { LIcon(icon, size = if (small) 14.dp else 16.dp, tint = c); Spacer(Modifier.width(6.dp)) }
        BtnText(text, c, small)
    }

@Composable
fun IconBtn(icon: String, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 36.dp, iconSize: Dp = 16.dp, tint: Color = pal.foreground) {
    Box(modifier.size(size).clip(CircleShape).press(onClick = onClick), contentAlignment = Alignment.Center) { LIcon(icon, size = iconSize, tint = tint) }
}

// ───────── Beviteli elemek ─────────
@Composable
fun PillInput(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, max: Int = 80, height: Dp = 44.dp, glass: Boolean = true,
              keyboardOptions: KeyboardOptions = KeyboardOptions.Default, onDone: (() -> Unit)? = null) {
    val f = LocalFonts.current
    val shape = RoundedCornerShape(50)
    BasicTextField(value, { onChange(it.take(max)) }, singleLine = true, keyboardOptions = keyboardOptions,
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone?.invoke() }, onSearch = { onDone?.invoke() }, onGo = { onDone?.invoke() }),
        textStyle = TextStyle(color = pal.foreground, fontSize = 16.sp, fontFamily = f.body), cursorBrush = SolidColor(pal.primary),
        modifier = modifier.fillMaxWidth().height(height).clip(shape).background(if (glass) pal.fieldBg else Color.Transparent, shape)
            .border(1.dp, pal.tint.copy(alpha = .12f), shape).padding(horizontal = 16.dp),
        decorationBox = { inner -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Txt(placeholder, size = 16f, color = pal.mutedForeground, maxLines = 1); inner() } })
}

@Composable
fun PPCheckbox(checked: Boolean, onChange: (Boolean) -> Unit) {
    val shape = RoundedCornerShape(4.dp)
    Box(Modifier.size(16.dp).clip(shape).background(if (checked) pal.primary else Color.Transparent, shape).border(1.dp, pal.primary, shape)
        .press { onChange(!checked) }, contentAlignment = Alignment.Center) { if (checked) LIcon("check", size = 12.dp, tint = pal.primaryForeground) }
}

@Composable
fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, size: Float = 14f, weight: Int = 400) =
    Row(modifier.press { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PPCheckbox(checked, onChange); Txt(label, size = size, weight = weight, modifier = Modifier.weight(1f, false))
    }

/** Be/ki kapcsoló (animált gombbal). */
@Composable
fun PPSwitch(on: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val x by androidx.compose.animation.core.animateDpAsState(if (on) 20.dp else 2.dp, harmonika(), label = "sw")
    val bg by androidx.compose.animation.animateColorAsState(if (on) pal.primary else pal.tint.copy(alpha = .16f), harmonika(), label = "swbg")
    Box(Modifier.size(44.dp, 26.dp).clip(RoundedCornerShape(50)).background(if (enabled) bg else bg.copy(alpha = .4f))
        .press(enabled) { onChange(!on) }) {
        Box(Modifier.offset(x = x, y = 2.dp).size(22.dp).shadow(2.dp, CircleShape).clip(CircleShape).background(if (on) pal.primaryForeground else Color.White))
    }
}

/** Egymást kizáró választók egy sorban (fülek, formátumok, bitráták). */
@Composable
fun <T> Segmented(items: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, modifier: Modifier = Modifier, enabled: (T) -> Boolean = { true }) =
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(pal.tint.copy(alpha = .06f)).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        items.forEach { it ->
            val on = it == selected; val en = enabled(it)
            Box(Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(11.dp)).background(if (on) pal.primary else Color.Transparent)
                .press(en) { onSelect(it) }, contentAlignment = Alignment.Center) {
                Txt(label(it), size = 12.5f, weight = if (on) 700 else 500, maxLines = 1,
                    color = when { on -> pal.primaryForeground; !en -> pal.mutedForeground.copy(alpha = .45f); else -> pal.foreground })
            }
        }
    }

/** Választható chipek több sorban (sok elemhez). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> ChipChoice(items: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, enabled: (T) -> Boolean = { true }) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { it ->
            val on = it == selected; val en = enabled(it)
            Box(Modifier.clip(RoundedCornerShape(50)).background(if (on) pal.primary else pal.tint.copy(alpha = .07f)).press(en) { onSelect(it) }
                .padding(horizontal = 10.dp, vertical = 6.dp)) {
                Txt(label(it), size = 12.5f, weight = if (on) 700 else 500, maxLines = 1,
                    color = when { on -> pal.primaryForeground; !en -> pal.mutedForeground.copy(alpha = .45f); else -> pal.foreground })
            }
        }
    }

@Composable
fun PPSlider(value: Float, onChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float>) =
    Slider(value, onChange, Modifier.noEdgeGesture(), valueRange = range, colors = SliderDefaults.colors(thumbColor = pal.primary, activeTrackColor = pal.primary, inactiveTrackColor = pal.muted))

// ───────── Biztonságos margó (mint a RepoPush, a gesztussávoktól is távol) ─────────
/**
 * A rendszersávok és a kijelző-kivágás, alul-felül a gesztussáv is. Oldalt keskeny margó marad (a tartalom 12 dp-jével
 * együtt 9 dp); a vissza-gesztust a húzható elemek (csúszkák, hullámformák) a
 * `noEdgeGesture()`-rel kizárják, így a szélen húzás azokon nem lép vissza.
 */
val SafeInsets: WindowInsets @Composable get() =
    WindowInsets.systemBars.union(WindowInsets.displayCutout).union(WindowInsets.safeGestures.only(WindowInsetsSides.Vertical))

/** Teljes képernyős nézet gyökere: a biztonságos terület; oldalt a tartalom 12 dp-s margójából 3 dp „kilóg”, így 9 dp marad. */
fun Modifier.screenSafe(): Modifier = composed { this.windowInsetsPadding(SafeInsets).padding(vertical = 2.dp).bleed(3.dp) }

/** A tartalom oldalt [by]-nyival szélesebb a helyénél (a belső 12 dp-s margókból így 9 dp marad a képernyő szélétől). */
fun Modifier.bleed(by: Dp): Modifier = this.layout { m, c ->
    val e = by.roundToPx()
    val w = if (c.hasBoundedWidth) c.maxWidth + 2 * e else c.maxWidth
    val p = m.measure(c.copy(minWidth = minOf(w, maxOf(c.minWidth, 0) + 2 * e), maxWidth = w))
    layout(c.maxWidth.takeIf { c.hasBoundedWidth } ?: p.width, p.height) { p.place(-e, 0) }
}

/** Húzható elem (csúszka, hullámforma): a rendszer vissza-gesztusa ezen a területen nem indul el. */
fun Modifier.noEdgeGesture(): Modifier = this.systemGestureExclusion()

// ───────── Egy képernyőn, görgetés nélkül ─────────
/** Ablakok és panelek: kitöltik a szélességet; ami nem fér el, görgethető. */
val LocalFlat = compositionLocalOf { false }

@Composable
fun ElasticScroll(modifier: Modifier = Modifier, maxHeight: Dp = Dp.Unspecified, content: @Composable ColumnScope.() -> Unit) =
    ScrollList(modifier.fillMaxWidth().then(if (maxHeight != Dp.Unspecified) Modifier.heightIn(max = maxHeight) else Modifier), content = content)

/**
 * Oszlop, amely kitölti a rendelkezésre álló szélességet; ha a tartalom magasabb a helynél, görgethető (puha szélekkel).
 * (Korábban kicsinyítéssel préselte be a tartalmat – az összenyomott, keskeny ablakokat eredményezett.)
 */
@Composable
fun FitColumn(modifier: Modifier = Modifier, @Suppress("UNUSED_PARAMETER") minScale: Float = 1f, horizontalAlignment: Alignment.Horizontal = Alignment.Start,
              verticalArrangement: Arrangement.Vertical = Arrangement.Top, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Column(modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithMask(scroll).verticalScroll(scroll),
        horizontalAlignment = horizontalAlignment, verticalArrangement = verticalArrangement, content = content)
}

/** Valódi lista (pl. projektek választása), amely a saját keretében görgethető; mindig adj neki felső magasság-korlátot. */
@Composable
fun ScrollList(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Column(modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithMask(scroll).verticalScroll(scroll), content = content)
}

/** A görgethető ablakrész felső magassága: álló módban a megadott érték, fekvő módban a képernyőhöz igazodik (így a gombsor mindig látszik). */
@Composable
fun dlgMax(portrait: Dp, reserve: Dp = 110.dp): Dp {
    if (!isLandscapeLayout()) return portrait
    val h = LocalConfiguration.current.screenHeightDp
    return (h - 16 - reserve.value).coerceAtLeast(96f).dp
}

/** Álló módban egymás alatt, fekvő módban egymás mellett (két oszlop) – így a hosszabb ablakok is kiférnek. */
@Composable
fun TwoPane(spacing: Dp = 12.dp, left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit) {
    if (isLandscapeLayout()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing), content = left)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing), content = right)
    } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing)) { left(); right() }
}

/**
 * Puha elhalványulás a görgethető terület szélein – csak ott, ahol tényleg van még tartalom: legfelül (görgetés
 * előtt) és legalul (a végén) a kártyák teljes fényerővel látszanak, a fade nem lóg rájuk.
 */
private fun Modifier.drawWithMask(scroll: ScrollState): Modifier = this.drawWithContent {
    drawContent()
    val h = 14.dp.toPx()
    val top = (scroll.value / h).coerceIn(0f, 1f)                          // mennyi van fölötte (0 = semmi)
    val bottom = ((scroll.maxValue - scroll.value) / h).coerceIn(0f, 1f)    // mennyi van alatta
    if (top > 0f) drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 1f - top), Color.Black), 0f, h),
        size = androidx.compose.ui.geometry.Size(size.width, h), blendMode = BlendMode.DstIn)
    if (bottom > 0f) drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Black.copy(alpha = 1f - bottom)), size.height - h, size.height),
        topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - h), size = androidx.compose.ui.geometry.Size(size.width, h), blendMode = BlendMode.DstIn)
}

// ───────── Ablak (Dialog): matt üveg, középen, a tartalom magasságához lágyan igazodik ─────────
@Composable
fun GlassDialog(onDismiss: () -> Unit, dismissable: Boolean = true, maxWidth: Dp = 390.dp, fullHeight: Boolean = false, compact: Boolean = true,
                visible: Boolean = true, onGone: () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = { if (dismissable) onDismiss() }, properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = dismissable, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // A háttér elmosása és sötétítése, hogy a szöveg jól olvasható legyen: Android 12+ valódi elmosás (ha a rendszer
        // engedi – energiatakarékos módban nem), egyébként erősebb sötétítés.
        val dlgView = LocalView.current
        val blurPx = with(LocalDensity.current) { 30.dp.roundToPx() }
        SideEffect {
            (dlgView.parent as? DialogWindowProvider)?.window?.let { w ->
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                if (android.os.Build.VERSION.SDK_INT >= 31 && w.windowManager.isCrossWindowBlurEnabled) {
                    w.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    w.attributes = w.attributes.also { it.blurBehindRadius = blurPx }
                    w.setDimAmount(.45f)
                } else w.setDimAmount(.65f)
            }
        }
        // Belépő és kilépő animáció (a webes fade + zoom 95%): a bezárás után az ablak az animáció végén távozik (onGone)
        val vis = remember { MutableTransitionState(false) }
        vis.targetState = visible
        LaunchedEffect(visible, vis.isIdle, vis.currentState) { if (!visible && vis.isIdle) onGone() }
        val land = isLandscapeLayout()
        val cfg = LocalConfiguration.current
        val shape = RoundedCornerShape(if (land) 24.dp else 28.dp)
        // Fekvő mód: a webes `[role=dialog].land-wide` – min(44rem, 100vw - 2rem), magasság: 100dvh - 1rem
        val w = if (land) minOf(720f, cfg.screenWidthDp - 32f, maxWidth.value * 1.6f).dp else maxWidth
        val maxH = if (land) (cfg.screenHeightDp - 16f).dp else (cfg.screenHeightDp * 0.94f).dp
        // A teljes képernyős Box csak a koppintást kapja el (a sötétítést és elmosást az ablak végzi, lásd fent)
        Box(Modifier.fillMaxSize().pointerInput(dismissable && visible) { detectTapGestures { if (dismissable && visible) onDismiss() } }
            .windowInsetsPadding(SafeInsets).imePadding().padding(horizontal = 3.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center) {
            AnimatedVisibility(vis, enter = fadeIn(tween(200)) + scaleIn(tween(200), 0.95f), exit = fadeOut(tween(150)) + scaleOut(tween(150), 0.95f)) {
                Box(Modifier.padding(horizontal = if (land) 0.dp else 6.dp).then(if (land) Modifier.width(w) else Modifier.widthIn(max = w).fillMaxWidth()).pointerInput(Unit) { detectTapGestures { } }) {
                    val flat = false                       // nincs egész-ablakos görgetés: a tartalom FitColumn-nal fér el
                    Column(Modifier.fillMaxWidth().animateContentSize(harmonika()).shadow(28.dp, shape, ambientColor = pal.shade.copy(.9f), spotColor = pal.shade.copy(.9f)).clip(shape).background(pal.glassStrong, shape).topHighlight(.10f).border(1.dp, pal.glassEdge, shape)
                        .then(if (fullHeight && land) Modifier.height(maxH) else Modifier.heightIn(max = maxH))) {
                        CompositionLocalProvider(LocalFlat provides flat) { content() }
                    }
                    if (dismissable) Box(Modifier.align(Alignment.TopEnd).padding(top = 14.dp, end = 14.dp).size(28.dp).clip(CircleShape).press(onClick = onDismiss), contentAlignment = Alignment.Center) {
                        LIcon("x", size = 16.dp, tint = pal.foreground.copy(alpha = .7f)) }
                }
            }
        }
    }
}

@Composable
fun PanelHeader(title: String, description: String? = null, compact: Boolean = true) =
    Column(Modifier.fillMaxWidth().padding(start = if (compact) 16.dp else 20.dp, top = if (compact) 16.dp else 20.dp, end = 48.dp, bottom = if (compact) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp)) {
        Txt(title, size = if (compact) 16f else 18f, weight = 700, display = true, lineHeight = if (compact) 24f else 20f)
        if (description != null) Txt(description, size = if (compact) 12f else 14f, color = pal.mutedForeground, lineHeight = 16f)
    }

/** Fejléc vissza-gombbal (Beállítások almenük, Szobám). */
@Composable
fun BackHeader(title: String, onBack: () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 12.dp, end = 48.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconBtn("chevron-left", "Vissza", onBack, size = 32.dp, iconSize = 20.dp)
        Txt(title, size = 16f, weight = 700, display = true, maxLines = 1)
    }

/** A harmónika: gördülő szakasz (grid-rows 0fr → 1fr, 240 ms) – a szoba-beállításnál látott mozgás. */
@Composable
fun Expansion(open: Boolean, content: @Composable ColumnScope.() -> Unit) =
    AnimatedVisibility(open, enter = expandVertically(harmonika()) + fadeIn(tween(ANIM_MS)), exit = shrinkVertically(harmonika()) + fadeOut(tween(160))) { Column(content = content) }

/** Fülváltás / nézetváltás: az új nézet átúszik, a magasság lágyan igazodik. */
// A régi nézet gyorsan elhalványul, utána úszik be az új (nincs átfedés, nincs „szellemkép”). A magasságot egyedül a GlassDialog
// `animateContentSize`-a animálja (harmónika); itt ugrik a célméretre, különben két animáció dolgozna egymás ellen.
@Composable
fun <T> ViewSwitch(state: T, content: @Composable (T) -> Unit) =
    AnimatedContent(state, transitionSpec = {
        (fadeIn(tween(ANIM_MS - 40, delayMillis = 90, easing = LinearOutSlowInEasing)) togetherWith fadeOut(tween(90))).using(SizeTransform(clip = false) { _, _ -> snap() })
    }, label = "view") { content(it) }

@Composable
fun Divider(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(1.dp).background(pal.border))
