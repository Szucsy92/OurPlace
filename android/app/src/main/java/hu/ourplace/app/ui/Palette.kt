// ══════════════════════════════════════════════════════════════════════════════
// Palette.kt — Színpaletta és színtémák
//
// Az AudioPull / RepoPush „sötét terminál” designja: mélyszürke háttér, áttetsző matt üvegkártyák, három színes
// háttérfény. Öt színtéma (alap zöld, korall, égkék, nap, ibolya) – a fejlécben a márkanévre duplán koppintva lépnek
// sorra; a téma az elsődleges színt, a kiemelést, a márkaszínt és a háttérfények árnyalatát cseréli. A térkép nap / hold
// gombja a világos alapra vált (a térkép kedvéért), a téma színei ott sötétebb árnyalattal jelennek meg.
// Az indítóikon színe a témát követi (MainActivity).
//
// Részei:
//   • Palette
//   • ThemeId – a témák (név, márkaszín, elsődleges szín, háttérfények)
//   • paletteFor() – sötét (AudioPull) vagy világos alap a téma színeivel
//   • LightPalette – a világos alap
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.ui.graphics.Color

// ───────── Paletta (a felület színei) ─────────
data class Palette(
    val background: Color,
    val foreground: Color,
    val surface: Color,
    val surfaceStrong: Color,
    val card: Color,
    val primary: Color,
    val primaryForeground: Color,
    val secondary: Color,
    val muted: Color,
    val mutedForeground: Color,
    val accent: Color,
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
    val mapFallback: Color,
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
)

/** A színtémák. A sorrend a váltás sorrendje; az `alias` az indítóikon activity-aliasa (AndroidManifest). lPrimary: világos alapon. */
enum class ThemeId(val key: String, val alias: String, val brand: Long, val primary: Long, val primaryFg: Long, val accent: Long,
                   val glowA: Long, val glowB: Long, val glowC: Long, val lPrimary: Long,
                   /** Útvonal-szín (sötét / világos térképen): a téma kiegészítő színe – zöldhöz rózsaszín-bíbor, kékhez sárga, sárgához kék, lilához zöld, korallhoz türkiz. */
                   val routeD: Long, val routeL: Long) {
    DEFAULT("default", "IconDefault", 0xFF3EE07A, 0xFF75E07C, 0xFF0A120A, 0xFF1B281B, 0x4C008B5B, 0x420C60A3, 0x38278733, 0xFF1E8A47, 0xFFFF4FD8, 0xFFD6249F),
    CORAL("coral", "IconCoral", 0xFFFF6F61, 0xFFFF7B6A, 0xFF22110E, 0xFF3A1D19, 0x4CB94642, 0x428B3B74, 0x38B64E10, 0xFFC8483B, 0xFF22E3D0, 0xFF0E9C8F),
    SKY("sky", "IconSky", 0xFF4CC3FF, 0xFF67CAFF, 0xFF071822, 0xFF112937, 0x4C007CBB, 0x424A54A6, 0x3800889B, 0xFF0B7DB5, 0xFFFFD60A, 0xFFE07B00),
    SUN("sun", "IconSun", 0xFFFFD23F, 0xFFFDD343, 0xFF211A03, 0xFF322807, 0x4C996700, 0x42954200, 0x38787700, 0xFFA87204, 0xFF3D8BFF, 0xFF1D5FD6),
    VIOLET("violet", "IconViolet", 0xFF9B6BFF, 0xFFA06CFF, 0xFFF9F7FF, 0xFF2C2047, 0x4C795BBF, 0x422E5BA6, 0x389C4EA1, 0xFF6D4BD8, 0xFF39E97B, 0xFF14A04B);

    /** A következő színtéma (körbe). */
    fun next(): ThemeId = entries[(ordinal + 1) % entries.size]

    companion object { fun of(key: String?): ThemeId = entries.firstOrNull { it.key == key } ?: DEFAULT }
}

// ───────── Paletta előállítása témából ─────────
/** Sötét alap: az AudioPull (RepoPush) alaptónusai, a téma csak a színes részeket adja. Világos alap: LightPalette a téma színeivel. */
fun paletteFor(t: ThemeId, dark: Boolean = true): Palette {
    if (!dark) {
        val p = Color(t.lPrimary)
        return LightPalette.copy(primary = p, ring = p, live = p, signal = p, glow = p.copy(alpha = .38f), brand = p, route = Color(t.routeL),
            glowA = Color(t.glowA).copy(alpha = .16f), glowB = Color(t.glowB).copy(alpha = .14f), glowC = Color(t.glowC).copy(alpha = .12f))
    }
    val primary = Color(t.primary)
    return Palette(
        background = Color(0xFF0C1014),
        foreground = Color(0xFFE3E8EE),
        surface = Color(0xFF1A2026),
        surfaceStrong = Color(0xFF232A30),
        card = Color(0x8C1A2026),
        primary = primary,
        primaryForeground = Color(t.primaryFg),
        secondary = Color(0xFF232A30),
        muted = Color(0xFF1D2227),
        mutedForeground = Color(0xFF9299A1),
        accent = Color(t.accent),
        destructive = Color(0xFFF14D4C),
        border = Color(0xFF282F35),
        input = Color(0xFF282F35),
        ring = primary,
        live = Color(0xFF75E07C),
        warn = Color(0xFFFBBF24),
        dialogBackdrop = Color(0x99050709),
        glassBg = Color(0x8C1A2026),
        glassStrong = Color(0xF013191F),          // az ablakok: szinte átlátszatlan, a mögöttük lévő réteget az ablak elmossa
        glassInset = Color(0x0DFFFFFF),
        glassEdge = Color(0x14FFFFFF),
        glow = primary.copy(alpha = .45f),
        tint = Color(0xFFFFFFFF),
        shade = Color(0xFF000001),
        fieldBg = Color(0x8C1A2026),
        mapFallback = Color(0xFF0C1014),
        veilColor = Color(0xFF0C1014),
        signal = primary,
        dark = true,
        brand = Color(t.brand),
        glowA = Color(t.glowA), glowB = Color(t.glowB), glowC = Color(t.glowC),
        route = Color(t.routeD),
    )
}

val DarkPalette = paletteFor(ThemeId.DEFAULT)

// ───────── Világos paletta ─────────
val LightPalette = Palette(
    background = Color(0xFFD6CEC1),
    foreground = Color(0xFF16202E),
    surface = Color(0xFFE2DBCF),
    surfaceStrong = Color(0xFFD9D0C1),
    card = Color(0xFFE5DFD3),
    primary = Color(0xFF0D8F84),
    primaryForeground = Color(0xFFF5FCFA),
    secondary = Color(0xFFCCC3B5),
    muted = Color(0xFFCEC6B9),
    mutedForeground = Color(0xFF434E5E),
    accent = Color(0xFFDE9C31),
    destructive = Color(0xFFD63D5C),
    border = Color(0xFFB5AD9F),
    input = Color(0xFFBCB3A5),
    ring = Color(0xFF00978A),
    live = Color(0xFF0D8F84),
    warn = Color(0xFFC98206),
    dialogBackdrop = Color(0x613D3022),
    glassBg = Color(0xCCDFD8CC),
    glassStrong = Color(0xF5E7E0D6),
    glassInset = Color(0x0D362C1C),
    glassEdge = Color(0x33433929),
    glow = Color(0x6100978A),
    tint = Color(0xFF322618),
    shade = Color(0xFF503F2B),
    fieldBg = Color(0xA6F2EEE6),
    mapFallback = Color(0xFFE4DCCB),
    veilColor = Color(0xFFCBC3B6),
    signal = Color(0xFF00978A),
    dark = false,
)
