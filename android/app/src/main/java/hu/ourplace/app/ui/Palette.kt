// ══════════════════════════════════════════════════════════════════════════════
// Palette.kt — Színpaletta és színtémák
//
// Az AudioPull / RepoPush „sötét terminál” designja: mélyszürke háttér, áttetsző matt üvegkártyák, három színes
// háttérfény. Öt színtéma (alap zöld, korall, égkék, nap, ibolya) – a fejlécben a márkanévre duplán koppintva lépnek
// sorra; a téma az elsődleges színt, a márkaszínt, a háttérfényeket és a sötét / világos alap árnyalatát cseréli – a
// felület és a térkép alaptónusai is a téma árnyalatában jelennek meg (víz és park természetes színben).
// Sötét alap: a mélyszürke alap a téma árnyalatában (zöldnél erdőzöld, korallnál barnás-bordó, égkéknél éjkék, napnál meleg
// barna, ibolyánál lilás) – szöveg ~15:1, halvány szöveg ≥ 6:1. A térkép nap / hold gombja a világos alapra vált: ez sem
// kiégető fehér, hanem tompított, színezett alap (zöldnél zsálya, korallnál barack-homok, égkéknél párás kék, napnál meleg
// krém, ibolyánál levendula) – szöveg ~9:1, halvány szöveg és kiemelő szín ≥ 4,5:1, gombfelirat ≥ 6:1.
// Az indítóikon színe a témát követi (MainActivity).
//
// Részei:
//   • Palette
//   • ThemeId – a témák (név, márkaszín, elsődleges szín, háttérfények, világos alap árnyalata)
//   • oklch() – szín az OKLCH térből (egyenletes világosság: a tónusok minden témában egyformán „erősek”)
//   • paletteFor() – sötét (AudioPull) vagy világos alap a téma színeivel
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.ui.graphics.Color

// ───────── Paletta (a felület színei) ─────────
data class Palette(
    val background: Color,
    val foreground: Color,
    val surfaceStrong: Color,
    val primary: Color,
    val primaryForeground: Color,
    val muted: Color,
    val mutedForeground: Color,
    val destructive: Color,
    val border: Color,
    val input: Color,
    val ring: Color,
    val live: Color,
    val warn: Color,
    val dialogBackdrop: Color,
    val glassBg: Color,
    val glassStrong: Color,
    val glassInset: Color,
    val glassEdge: Color,
    val glow: Color,
    val tint: Color,
    val shade: Color,
    val fieldBg: Color,
    val veilColor: Color,
    val signal: Color,
    val dark: Boolean,
    /** A márkanév kezdőbetűi és jele (az indítóikon színe). */
    val brand: Color = signal,
    /** A három háttérfény (jobbra fent, balra középen, lent) – a téma árnyalataiban. */
    val glowA: Color = Color.Transparent,
    val glowB: Color = Color.Transparent,
    val glowC: Color = Color.Transparent,
    /** A navigációs útvonal színe: a téma színével erősen kontrasztos (kiegészítő) szín, hogy a térképen kiugorjon. */
    val route: Color = Color(0xFFFF4FD8),
    /** Az alap árnyalata (OKLCH fok) – a térkép is ebben a tónusban színeződik (sötétben és világosban is). */
    val hue: Float = 0f,
)

/**
 * A színtémák. A sorrend a váltás sorrendje; az `alias` az indítóikon activity-aliasa (AndroidManifest).
 * lPrimary: a kiemelő szín világos alapon (a háttéren ≥ 4,6:1, az ablakon ≥ 5:1 kontrasztú, így szövegként is olvasható);
 * nHue: a sötét és a világos alap árnyalata (OKLCH fok).
 */
enum class ThemeId(val key: String, val alias: String, val brand: Long, val primary: Long, val primaryFg: Long,
                   val glowA: Long, val glowB: Long, val glowC: Long, val lPrimary: Long, val nHue: Float,
                   /** Útvonal-szín (sötét / világos térképen): a téma kiegészítő színe – zöldhöz rózsaszín-bíbor, kékhez sárga, sárgához kék, lilához zöld, korallhoz türkiz. */
                   val routeD: Long, val routeL: Long) {
    DEFAULT("default", "IconDefault", 0xFF3EE07A, 0xFF75E07C, 0xFF0A120A, 0x4C008B5B, 0x420C60A3, 0x38278733, 0xFF03661A, 145f, 0xFFFF4FD8, 0xFFD6249F),
    CORAL("coral", "IconCoral", 0xFFFF6F61, 0xFFFF7B6A, 0xFF22110E, 0x4CB94642, 0x428B3B74, 0x38B64E10, 0xFFA12E01, 48f, 0xFF22E3D0, 0xFF0E9C8F),
    SKY("sky", "IconSky", 0xFF4CC3FF, 0xFF67CAFF, 0xFF071822, 0x4C007CBB, 0x424A54A6, 0x3800889B, 0xFF055E83, 234f, 0xFFFFD60A, 0xFFE07B00),
    SUN("sun", "IconSun", 0xFFFFD23F, 0xFFFDD343, 0xFF211A03, 0x4C996700, 0x42954200, 0x38787700, 0xFF7C4B02, 82f, 0xFF3D8BFF, 0xFF1D5FD6),
    // Ibolya: sötét gombfelirat (a fehér a világoslila gombon csak 3,3:1 volt, így 5,4:1)
    VIOLET("violet", "IconViolet", 0xFF9B6BFF, 0xFFA06CFF, 0xFF160B2E, 0x4C795BBF, 0x422E5BA6, 0x389C4EA1, 0xFF683EAE, 296f, 0xFF39E97B, 0xFF14A04B);

    /** A következő színtéma (körbe). */
    fun next(): ThemeId = entries[(ordinal + 1) % entries.size]

    companion object { fun of(key: String?): ThemeId = entries.firstOrNull { it.key == key } ?: DEFAULT }
}

// ───────── OKLCH szín ─────────
/**
 * Szín az OKLCH térből: [l] világosság (0..1), [c] telítettség, [h] árnyalat (fok). Az egyenletes világosság miatt ugyanaz az
 * L minden árnyalatban egyformán világosnak hat – így a témák világos alapjai egyformán kímélik a szemet. A megjeleníthető
 * tartományon kívüli összetevőket levágja.
 */
fun oklch(l: Float, c: Float, h: Float, alpha: Float = 1f): Color {
    val hr = Math.toRadians(h.toDouble()); val a = c * Math.cos(hr); val b = c * Math.sin(hr)
    val l1 = l + 0.3963377774 * a + 0.2158037573 * b
    val m1 = l - 0.1055613458 * a - 0.0638541728 * b
    val s1 = l - 0.0894841775 * a - 1.2914855480 * b
    val lc = l1 * l1 * l1; val mc = m1 * m1 * m1; val sc = s1 * s1 * s1
    /** Lineáris → sRGB (gamma), levágással. */
    fun enc(x: Double): Float { val v = x.coerceIn(0.0, 1.0); return (if (v <= 0.0031308) 12.92 * v else 1.055 * Math.pow(v, 1 / 2.4) - 0.055).toFloat() }
    return Color(enc(4.0767416621 * lc - 3.3077115913 * mc + 0.2309699292 * sc), enc(-1.2684380046 * lc + 2.6097574011 * mc - 0.3413193965 * sc),
        enc(-0.0041960863 * lc - 0.7034186147 * mc + 1.7076147010 * sc), alpha)
}

// ───────── Paletta előállítása témából ─────────
/**
 * Sötét alap: az AudioPull (RepoPush) mélyszürke alapjának világossága és kontrasztja, a téma árnyalatában (enyhén színezve);
 * a téma a színes részeket is adja. Világos alap: lightPalette.
 */
fun paletteFor(t: ThemeId, dark: Boolean = true): Palette {
    if (!dark) return lightPalette(t)
    val h = t.nHue
    /** Semleges sötét tónus a téma árnyalatában. */
    fun n(l: Float, c: Float, a: Float = 1f) = oklch(l, c, h, a)
    val primary = Color(t.primary)
    return Palette(
        background = n(.171f, .014f),
        foreground = n(.929f, .008f),
        surfaceStrong = n(.281f, .018f),
        primary = primary,
        primaryForeground = Color(t.primaryFg),
        muted = n(.249f, .015f),
        mutedForeground = n(.68f, .016f),
        destructive = Color(0xFFF14D4C),
        border = n(.301f, .018f),
        input = n(.301f, .018f),
        ring = primary,
        live = Color(0xFF75E07C),
        warn = Color(0xFFFBBF24),
        dialogBackdrop = n(.127f, .009f, .60f),
        glassBg = n(.24f, .018f, .55f),
        glassStrong = n(.21f, .018f, .94f),          // az ablakok: szinte átlátszatlan, a mögöttük lévő réteget az ablak elmossa
        glassInset = Color(0x0DFFFFFF),
        glassEdge = Color(0x14FFFFFF),
        glow = primary.copy(alpha = .45f),
        tint = Color(0xFFFFFFFF),
        shade = Color(0xFF000001),
        fieldBg = n(.24f, .018f, .55f),
        veilColor = n(.171f, .014f),
        signal = primary,
        dark = true,
        brand = Color(t.brand),
        glowA = Color(t.glowA), glowB = Color(t.glowB), glowC = Color(t.glowC),
        route = Color(t.routeD),
        hue = h,
    )
}

val DarkPalette = paletteFor(ThemeId.DEFAULT)

// ───────── Világos paletta ─────────
/**
 * Világos alap a téma árnyalatában: tompított (a legvilágosabb felület is csak ~72%-os fényerejű, nem fehér), enyhén színezett
 * semleges tónusok; sötét, de nem fekete szöveg (~9:1). Hiba- és figyelmeztető szín témától függetlenül, olvasható erősséggel.
 */
private fun lightPalette(t: ThemeId): Palette {
    val h = t.nHue
    /** Semleges tónus a téma árnyalatában. */
    fun n(l: Float, c: Float, a: Float = 1f) = oklch(l, c, h, a)
    val p = Color(t.lPrimary)
    return Palette(
        background = n(.855f, .022f),
        foreground = n(.28f, .03f),
        surfaceStrong = n(.835f, .022f),
        primary = p,
        primaryForeground = n(.965f, .008f),
        muted = n(.825f, .02f),
        mutedForeground = n(.45f, .03f),
        destructive = oklch(.48f, .17f, 12f),
        border = n(.74f, .022f),
        input = n(.76f, .022f),
        ring = p,
        live = p,
        warn = oklch(.50f, .11f, 65f),
        dialogBackdrop = n(.30f, .035f, .38f),
        glassBg = n(.88f, .016f, .80f),
        glassStrong = n(.895f, .014f, .96f),
        glassInset = n(.26f, .03f, .05f),
        glassEdge = n(.33f, .035f, .20f),
        glow = p.copy(alpha = .38f),
        tint = n(.26f, .03f),
        shade = n(.33f, .035f),
        fieldBg = n(.915f, .012f, .65f),
        veilColor = n(.80f, .022f),
        signal = p,
        dark = false,
        brand = p,
        glowA = oklch(.72f, .09f, h, .22f), glowB = oklch(.74f, .07f, (h + 40f) % 360f, .18f), glowC = oklch(.76f, .06f, (h + 330f) % 360f, .16f),
        route = Color(t.routeL),
        hue = h,
    )
}
