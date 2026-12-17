// ══════════════════════════════════════════════════════════════════════════════
// JournalUi.kt — A saját napló ablaka (saját kapszula hosszú nyomása → Napló)
//
// Nap / hét / hónap / év váltó; a diagram az időszak bontása: év → hónapok, hónap → hetek, hét → napok (koppintásra lefúr,
// vissza gombbal / a rendszer vissza-gesztusával visszalép), nap → 24 órás sáv. Színek: otthon, más helyeken, úton, nincs adat.
// Alatta a megoszlás, napnál az idővonal (tartózkodások, utak, adathiány), hosszabb időszaknál a helyek (ugyanaz a hely egy
// sor, a látogatások számával) és az utazás összesítése.
//
// Részei:
//   • Színek (validált hármas a téma árnyalatához igazítva)
//   • Szövegek: időtartam, távolság, dátumok, címek
//   • JournalPanel – az ablak
//   • Diagram: oszlopok (bontás), napi sáv
//   • Megoszlás (jelmagyarázat értékekkel)
//   • Idővonal-sor, helylista, utazás
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.domain.*
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.util.Locale

// ───────── Színek ─────────
/** A diagram színei: otthon, más helyeken, úton (validált hármas: színtévesztéssel is elkülönül), nincs adat, üres sáv. */
private data class JColors(val home: Color, val place: Color, val travel: Color, val nodata: Color, val track: Color) {
    /** A fajta színe. */
    fun of(k: JKind) = when (k) { JKind.HOME -> home; JKind.PLACE -> place; JKind.TRAVEL -> travel; JKind.NODATA -> nodata }
}

/**
 * Színek a témához: az otthon a téma színéhez legközelebbi a validált készletből (kék, narancs, türkiz, ibolya), a másik kettő
 * a többi. Sötét és világos módban külön (a háttérhez lépcsőzött) árnyalatok.
 */
@Composable
private fun journalColors(): JColors {
    val p = pal
    val blue = if (p.dark) Color(0xFF338CED) else Color(0xFF1F6FCC)
    val orange = if (p.dark) Color(0xFFE76624) else Color(0xFFC4531A)
    val aqua = if (p.dark) Color(0xFF00A888) else Color(0xFF008A6F)
    val violet = if (p.dark) Color(0xFF9887EF) else Color(0xFF5B3FD0)
    val (h, pl, tr) = when (p.hue.toInt()) {
        145 -> Triple(aqua, blue, orange)        // zöld téma
        48 -> Triple(orange, blue, aqua)         // korall
        234 -> Triple(blue, aqua, orange)        // ég
        82 -> Triple(orange, blue, aqua)         // nap
        else -> Triple(violet, orange, aqua)     // ibolya
    }
    return JColors(h, pl, tr, p.mutedForeground.copy(alpha = .45f), p.tint.copy(alpha = .07f))
}

// ───────── Szövegek ─────────
private val MONTHS = listOf("január", "február", "március", "április", "május", "június", "július", "augusztus", "szeptember", "október", "november", "december")
private val MON_SHORT = listOf("jan.", "febr.", "márc.", "ápr.", "máj.", "jún.", "júl.", "aug.", "szept.", "okt.", "nov.", "dec.")
private val MON3 = listOf("jan", "feb", "már", "ápr", "máj", "jún", "júl", "aug", "sze", "okt", "nov", "dec")
private val DAYS = listOf("hétfő", "kedd", "szerda", "csütörtök", "péntek", "szombat", "vasárnap")
private val DAY1 = listOf("H", "K", "Sze", "Cs", "P", "Szo", "V")

/** Időtartam röviden: 34 p, 8 ó 10 p, 3 nap 4 ó. */
private fun span(ms: Long): String {
    val m = ms / 60_000
    return when {
        m < 1 -> "<1 p"
        m < 60 -> "$m p"
        m < 48 * 60 -> if (m % 60 == 0L) "${m / 60} ó" else "${m / 60} ó ${m % 60} p"
        else -> if (m % 1440 / 60 == 0L) "${m / 1440} nap" else "${m / 1440} nap ${m % 1440 / 60} ó"
    }
}

/** Távolság: 850 m, 12,4 km, 214 km. */
private fun dist(m: Double): String = when {
    m < 1000 -> "${Math.round(m)} m"
    m < 100_000 -> String.format(Locale.US, "%.1f km", m / 1000).replace('.', ',')
    else -> "${Math.round(m / 1000)} km"
}

/** Rövid dátum: dec. 17. */
private fun short(d: LocalDate) = "${MON_SHORT[d.monthValue - 1]} ${d.dayOfMonth}."

/** Óra:perc; ha nem az adott napra esik, dátummal; becsült időnél „~”. */
private fun clock(t: Long, day: LocalDate?, zone: ZoneId, approx: Boolean = false): String {
    val z = Instant.ofEpochMilli(t).atZone(zone)
    val hm = String.format(Locale.US, "%02d:%02d", z.hour, z.minute)
    return (if (approx) "~" else "") + (if (day == null || z.toLocalDate() == day) hm else "${short(z.toLocalDate())} $hm")
}

/** Időköz két dátummal: dec. 14–20. / dec. 28. – jan. 3. */
private fun range(a: LocalDate, b: LocalDate): String = when {
    a == b -> short(a)
    a.month == b.month -> "${MON_SHORT[a.monthValue - 1]} ${a.dayOfMonth}–${b.dayOfMonth}."
    else -> "${short(a)} – ${short(b)}"
}

/** Az időszak címe és alcíme (Ma · 2026. december 17., csütörtök / 51. hét · dec. 14–20. / 2026. december / 2026). */
private fun titleOf(p: JPeriod, today: LocalDate): Pair<String, String?> = when (p.level) {
    JLevel.DAY -> (when (p.first) { today -> "Ma"; today.minusDays(1) -> "Tegnap"; else -> short(p.first) }) to
        "${p.first.year}. ${MONTHS[p.first.monthValue - 1]} ${p.first.dayOfMonth}., ${DAYS[p.first.dayOfWeek.value - 1]}"
    JLevel.WEEK -> "${p.first.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)}. hét" to range(p.first, p.last) + (if (p.first.year != today.year) " (${p.first.year})" else "")
    JLevel.MONTH -> "${p.first.year}. ${MONTHS[p.first.monthValue - 1]}" to null
    JLevel.YEAR -> "${p.first.year}" to null
}

/** Egy oszlop felirata: hónap (jan), hét napjai (1–6.), nap (H 14). */
private fun barLabel(k: JPeriod): String = when (k.level) {
    JLevel.MONTH -> MON3[k.first.monthValue - 1]
    JLevel.WEEK -> if (k.first == k.last) "${k.first.dayOfMonth}." else "${k.first.dayOfMonth}–${k.last.dayOfMonth}."
    JLevel.DAY -> "${DAY1[k.first.dayOfWeek.value - 1]}\n${k.first.dayOfMonth}"
    JLevel.YEAR -> "${k.first.year}"
}

/** A szint neve a váltón. */
private fun levelName(l: JLevel) = when (l) { JLevel.DAY -> "Nap"; JLevel.WEEK -> "Hét"; JLevel.MONTH -> "Hónap"; JLevel.YEAR -> "Év" }

/** Közlekedési mód neve. */
private fun modeName(m: TransportMode) = when (m) { TransportMode.WALK -> "gyalog"; TransportMode.BIKE -> "kerékpár"; TransportMode.CAR -> "autó" }

/** Módok egy sorban, a leghosszabb elöl (autó 15 p · gyalog 3 p). */
private fun modesLine(m: Map<TransportMode, Long>) = m.entries.filter { it.value >= 60_000 }.sortedByDescending { it.value }.joinToString(" · ") { "${modeName(it.key)} ${span(it.value)}" }

// ───────── Az ablak ─────────
/**
 * A saját napló ablaka. Nyitáskor a mai nap; a váltóval hét / hónap / év. Az oszlopra koppintva lefúr (hónap → hetek → napok),
 * a „Vissza” és a rendszer vissza-gesztusa visszalép. Hosszan nyomva egy oszlopon: az értékei a megoszlás fölött.
 */
@Composable
fun JournalPanel() {
    val g = (LocalContext.current.applicationContext as OurPlaceApp).graph
    val j by g.journal.data.collectAsState()
    val places by g.places.collectAsState()
    val favs by g.navigator.favorites.collectAsState()
    // Félpercenként frissül (a nyitott tartózkodás és a mai sáv vége a „most”)
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(30_000); value = System.currentTimeMillis() } }
    val zone = remember { ZoneId.systemDefault() }
    val today = dayOf(now, zone)
    val homeFav = favs.firstOrNull { it.kind == FavKind.HOME }?.pos
    val isHome = remember(places, homeFav) { homeTester(places, homeFav) }
    val rows = remember(j, isHome, now) { journalRows(j, isHome, now) }
    val dataStart = rows.firstOrNull()?.start ?: j.startedAt
    val c = journalColors()
    LaunchedEffect(Unit) { g.journal.resolveLabels(30) }

    var period by remember { mutableStateOf(periodOf(JLevel.DAY, dayOf(System.currentTimeMillis(), zone), zone)) }
    val stack = remember { mutableStateListOf<JPeriod>() }
    var peek by remember(period) { mutableStateOf<JPeriod?>(null) }
    androidx.activity.compose.BackHandler(enabled = stack.isNotEmpty()) { period = stack.removeAt(stack.lastIndex) }
    /** Ugrás egy időszakra (lefúrásnál a visszalépéshez megjegyezve). */
    fun go(p: JPeriod, keep: Boolean) { if (keep) stack.add(period); period = p }

    PanelHeader("Napló", "Hol voltál, mennyi ideig, mennyit utaztál. Csak ezen a telefonon.")
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Segmented(JLevel.values().toList(), period.level, ::levelName, { lv ->
            stack.clear()
            val anchor = if (now in period.from until period.to) today else period.first
            period = periodOf(lv, anchor, zone)
        })
        // ── Lapozás: előző / következő időszak; lefúrás után visszalépés ──
        val (title, sub) = titleOf(period, today)
        val prev = period.shift(-1, zone); val next = period.shift(1, zone)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.alpha(if (prev.to > dataStart) 1f else .3f)) { IconBtn("chevron-left", "Előző", { if (prev.to > dataStart) go(prev, false) }, size = 34.dp, iconSize = 20.dp) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Txt(title, size = 15f, weight = 700, display = true, maxLines = 1)
                if (sub != null) Txt(sub, size = 11.5f, color = pal.mutedForeground, maxLines = 1)
            }
            Box(Modifier.alpha(if (next.from <= now) 1f else .3f)) { IconBtn("chevron-right", "Következő", { if (next.from <= now) go(next, false) }, size = 34.dp, iconSize = 20.dp) }
        }
        if (stack.isNotEmpty()) {
            val up = stack.last()
            Row(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).press { period = stack.removeAt(stack.lastIndex) }
                .padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                LIcon("arrow-left", size = 14.dp, tint = pal.primary)
                Txt("Vissza: ${titleOf(up, today).let { (a, b) -> if (up.level == JLevel.WEEK && b != null) "$a ($b)" else a }}", size = 12f, weight = 600, color = pal.primary, maxLines = 1)
            }
        }
    }
    ElasticScroll(Modifier.padding(horizontal = 16.dp), maxHeight = dlgMax(560.dp)) {
        Column(Modifier.padding(top = 10.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // ── Diagram ──
            if (period.level == JLevel.DAY) DayStrip(rows, period, now, zone, c)
            else {
                val kids = remember(period) { period.children(zone) }
                JournalBars(kids, rows, now, dataStart, c, onPick = { k -> go(periodOf(k.level, k.first, zone), true) }, onPeek = { peek = it })
            }
            // ── Megoszlás (hosszan nyomott oszlopnál annak az értékei) ──
            val pk = peek
            val shown = pk ?: period
            val totals = remember(rows, shown) { journalTotals(rows, shown.from, shown.to) }
            if (pk != null) Txt("${titleOf(pk, today).let { (a, b) -> if (pk.level == JLevel.WEEK && b != null) b else a }} – hosszan nyomva; koppints a lebontáshoz", size = 11f, color = pal.mutedForeground)
            if (totals.total == 0L) Txt(if (shown.to <= dataStart) "Erről az időszakról nincs adat: a napló ${short(dayOf(dataStart, zone))} óta rögzít." else "Még nincs adat erre az időszakra.",
                size = 12.5f, color = pal.mutedForeground, lineHeight = 17f)
            else Breakdown(totals, c)
            if (period.from < dataStart && period.to > dataStart && totals.total > 0) Txt("A napló ${short(dayOf(dataStart, zone))} ${clock(dataStart, dayOf(dataStart, zone), zone)} óta rögzít.", size = 11f, color = pal.mutedForeground)

            // ── Részletek: napnál idővonal, hosszabb időszaknál helyek és utazás ──
            if (period.level == JLevel.DAY) {
                val dayRows = rows.filter { it.end > period.from && it.start < period.to }
                if (dayRows.isNotEmpty()) {
                    Section("Idővonal")
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { for (r in dayRows) RowItem(r, period, j.trips, zone, c) }
                }
            } else {
                val sums = remember(rows, period) { journalPlaces(rows, period.from, period.to) }
                val travel = remember(rows, j.trips, period) { journalTravel(rows, j.trips, period.from, period.to) }
                if (sums.isNotEmpty()) {
                    Section("Helyek")
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (s in sums.take(30)) PlaceItem(s, c, zone)
                        if (sums.size > 30) Txt("és még ${sums.size - 30} hely", size = 11.5f, color = pal.mutedForeground)
                    }
                }
                if (travel.ms > 0) { Section("Utazás"); TravelCard(travel, c) }
            }

            // ── Lábléc: adatvédelem, törlés ──
            var confirm by remember { mutableStateOf(false) }
            Divider()
            Txt("A napló csak ezen a telefonon van, senkinek sem megy el. A helyek neve: mentett hely, különben település; utcanév, ha a címek engedélyezve vannak. " +
                "Kikapcsolt megosztásnál ritkább a mérés, ezért ott a rövid megállások kimaradhatnak, a távolság pedig légvonalbeli („~”).",
                size = 11f, color = pal.mutedForeground, lineHeight = 15f)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (confirm) {
                    TextBtn("Mégsem", { confirm = false }, variant = Variant.Outline, small = true)
                    TextBtn("Végleges törlés", { g.journal.clear(); confirm = false; stack.clear(); g.toast("success", "A napló törölve") }, variant = Variant.Destructive, small = true, icon = "trash-2")
                } else TextBtn("Napló törlése", { confirm = true }, variant = Variant.Outline, small = true, icon = "trash-2")
            }
        }
    }
}

/** Szakaszcím a listák fölött. */
@Composable
private fun Section(text: String) = Txt(text, size = 12f, weight = 700, color = pal.mutedForeground, letterSpacing = .3f)

// ───────── Diagram ─────────
/**
 * Oszlopok: minden oszlop egy rész-időszak (hónap / hét / nap) teljes ideje; alulról felfelé otthon, más helyeken, úton, nincs
 * adat, a maradék (a napló előtt, a jövő) üres sáv. Koppintás: lefúrás; hosszú nyomás: az oszlop értékei.
 */
@Composable
private fun JournalBars(kids: List<JPeriod>, rows: List<JRow>, now: Long, dataStart: Long, c: JColors,
                        onPick: (JPeriod) -> Unit, onPeek: (JPeriod) -> Unit) {
    val totals = remember(kids, rows) { kids.map { journalTotals(rows, it.from, it.to) } }
    /** Melyik oszlopra esik a vízszintes pont. */
    fun hit(x: Float, w: Float) = (x / (w / kids.size)).toInt().coerceIn(0, kids.size - 1)
    val desc = kids.zip(totals).joinToString("; ") { (k, t) -> "${barLabel(k).replace('\n', ' ')}: otthon ${span(t.home)}, más helyen ${span(t.place)}, úton ${span(t.travel)}" }
    Canvas(Modifier.fillMaxWidth().height(150.dp).semantics { contentDescription = desc }.pointerInput(kids, now) {
        detectTapGestures(
            onTap = { o -> val k = kids[hit(o.x, size.width.toFloat())]; if (k.from <= now && k.to > dataStart) onPick(k) },
            onLongPress = { o -> onPeek(kids[hit(o.x, size.width.toFloat())]) })
    }) {
        val slot = size.width / kids.size
        val bw = minOf(slot * .58f, 26.dp.toPx()); val r = 4.dp.toPx(); val gap = 2.dp.toPx()
        kids.forEachIndexed { i, k ->
            val x = i * slot + (slot - bw) / 2
            val t = totals[i]
            clipPath(Path().apply { addRoundRect(RoundRect(x, 0f, x + bw, size.height, CornerRadius(r))) }) {
                drawRect(c.track, Offset(x, 0f), Size(bw, size.height))
                val whole = (k.to - k.from).toFloat()
                var y = size.height
                for ((ms, col) in listOf(t.home to c.home, t.place to c.place, t.travel to c.travel, t.nodata to c.nodata)) {
                    if (ms <= 0L) continue
                    val h = size.height * ms / whole
                    drawRect(col, Offset(x, y - h + gap), Size(bw, maxOf(0f, h - gap)))
                    y -= h
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth()) {
        for (k in kids) {
            val cur = now in k.from until k.to; val future = k.from > now
            Txt(barLabel(k), Modifier.weight(1f), size = 10f, weight = if (cur) 700 else 500, align = TextAlign.Center, lineHeight = 12f, maxLines = 2,
                color = when { cur -> pal.foreground; future -> pal.mutedForeground.copy(alpha = .5f); else -> pal.mutedForeground })
        }
    }
}

/** A nap 24 órás sávja: a tartózkodások és utak a színükkel, a „most” jelöléssel; alatta az órák. */
@Composable
private fun DayStrip(rows: List<JRow>, p: JPeriod, now: Long, zone: ZoneId, c: JColors) {
    val fg = pal.foreground
    val inDay = rows.filter { it.end > p.from && it.start < p.to }
    Canvas(Modifier.fillMaxWidth().height(28.dp).semantics { contentDescription = "A nap idővonala" }) {
        val whole = (p.to - p.from).toFloat(); val gap = 2.dp.toPx()
        clipPath(Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(4.dp.toPx()))) }) {
            drawRect(c.track)
            for (r in inDay) {
                val x0 = size.width * (maxOf(r.start, p.from) - p.from) / whole; val x1 = size.width * (minOf(r.end, p.to) - p.from) / whole
                val w = if (x1 >= size.width - .5f) x1 - x0 else x1 - x0 - gap
                if (w > 0) drawRect(c.of(r.kind), Offset(x0, 0f), Size(w, size.height))
            }
        }
        if (now in p.from until p.to) {
            val x = size.width * (now - p.from) / whole
            drawRect(fg, Offset(x - 1.dp.toPx(), -2.dp.toPx()), Size(2.dp.toPx(), size.height + 4.dp.toPx()))
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (h in listOf("0", "6", "12", "18", "24")) Txt(h, size = 10f, color = pal.mutedForeground)
    }
}

// ───────── Megoszlás ─────────
/** A megoszlás: színjel, név, idő és arány (a szöveg a szöveg színével; a színt a jel hordozza). */
@Composable
private fun Breakdown(t: JTotals, c: JColors) {
    val all = t.total.coerceAtLeast(1L)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((name, ms, col) in listOf(Triple("Otthon", t.home, c.home), Triple("Más helyeken", t.place, c.place), Triple("Úton", t.travel, c.travel), Triple("Nincs adat", t.nodata, c.nodata))) {
            if (ms == 0L && name == "Nincs adat") continue
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(col))
                Txt(name, Modifier.weight(1f), size = 13f, weight = 600, maxLines = 1)
                Txt(span(ms), size = 13f, weight = 600)
                Txt("${Math.round(ms * 100.0 / all)}%", Modifier.widthIn(min = 38.dp), size = 12f, color = pal.mutedForeground, align = TextAlign.End)
            }
        }
    }
}

// ───────── Idővonal-sor, helylista, utazás ─────────
/** Egy idővonal-sor: tartózkodás (hely, mettől meddig, mennyi), út (honnan hova, mennyi, mivel, hol át), vagy adathiány. */
@Composable
private fun RowItem(r: JRow, p: JPeriod, trips: List<JTrip>, zone: ZoneId, c: JColors) {
    val col = c.of(r.kind)
    val s = r.stay
    val trip = remember(r, trips) { if (r.kind == JKind.TRAVEL) journalTripOf(r, trips) else null }
    val icon = when (r.kind) {
        JKind.HOME -> "house"; JKind.PLACE -> "map-pin"; JKind.NODATA -> "info"
        JKind.TRAVEL -> when (trip?.modes?.maxByOrNull { it.value }?.key) { TransportMode.CAR -> "car"; TransportMode.BIKE -> "bike"; TransportMode.WALK -> "footprints"; null -> "route" }
    }
    val title = when (r.kind) {
        JKind.HOME, JKind.PLACE -> s!!.label + (if (s.parts > 1) " (${s.parts} szakasz)" else "")
        JKind.TRAVEL -> "Úton" + listOfNotNull(r.from?.label, r.to?.label).takeIf { it.isNotEmpty() }?.let { ": " + (r.from?.label ?: "?") + " → " + (r.to?.label ?: "…") }.orEmpty()
        JKind.NODATA -> "Nincs adat"
    }
    val open = s?.open == true
    val start = s?.start ?: r.start; val end = s?.end ?: r.end
    val time = if (open) "${clock(start, p.first, zone, s!!.approxStart)} óta" else "${clock(start, p.first, zone, s?.approxStart == true)} – ${clock(end, p.first, zone, s?.approxEnd == true)}"
    Row(Modifier.fillMaxWidth().glassInset().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(col.copy(alpha = .16f)), contentAlignment = Alignment.Center) { LIcon(icon, size = 15.dp, tint = col) }
        Column(Modifier.weight(1f)) {
            Txt(title, size = 13.5f, weight = 600, maxLines = 2, lineHeight = 17f)
            Txt("$time · ${span(end - start)}", size = 11.5f, color = pal.mutedForeground, maxLines = 1)
            if (trip != null) {
                val parts = listOfNotNull(trip.distM.takeIf { it >= 50 }?.let { (if (trip.estimated) "~" else "") + dist(it) + if (trip.estimated) " légvonalban" else "" },
                    modesLine(trip.modes).takeIf { it.isNotEmpty() }, trip.via.takeIf { it.isNotEmpty() }?.let { "át: " + it.take(6).joinToString(", ") })
                if (parts.isNotEmpty()) Txt(parts.joinToString(" · "), size = 11.5f, color = pal.mutedForeground, lineHeight = 15f)
            }
            if (r.kind == JKind.NODATA) Txt("A telefon ki volt kapcsolva, vagy nem futott a mérés.", size = 11.5f, color = pal.mutedForeground, lineHeight = 15f)
        }
    }
}

/** Egy hely az időszakban: név, hányszor, utoljára mikor, összesen mennyi idő. */
@Composable
private fun PlaceItem(s: JPlaceSum, c: JColors, zone: ZoneId) {
    val col = if (s.home) c.home else c.place
    Row(Modifier.fillMaxWidth().glassInset().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(col.copy(alpha = .16f)), contentAlignment = Alignment.Center) { LIcon(if (s.home) "house" else "map-pin", size = 15.dp, tint = col) }
        Column(Modifier.weight(1f)) {
            Txt(s.label, size = 13.5f, weight = 600, maxLines = 2, lineHeight = 17f)
            Txt((if (s.visits > 1) "${s.visits} alkalom · " else "") + "utoljára ${short(dayOf(s.last - 1, zone))}", size = 11.5f, color = pal.mutedForeground, maxLines = 1)
        }
        Txt(span(s.ms), size = 13f, weight = 600)
    }
}

/** Az utazás összesítése: idő, távolság (részben légvonalban: „~”), módok, érintett települések. */
@Composable
private fun TravelCard(t: JTravelSum, c: JColors) {
    Row(Modifier.fillMaxWidth().glassInset().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(c.travel.copy(alpha = .16f)), contentAlignment = Alignment.Center) { LIcon("route", size = 15.dp, tint = c.travel) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Txt(span(t.ms) + (if (t.distM >= 50) " · " + (if (t.estimated) "~" else "") + dist(t.distM) else ""), size = 13.5f, weight = 600)
            modesLine(t.modes).takeIf { it.isNotEmpty() }?.let { Txt(it, size = 11.5f, color = pal.mutedForeground) }
            if (t.via.isNotEmpty()) Txt("Települések: " + t.via.take(10).joinToString(", ") + (if (t.via.size > 10) " …" else ""), size = 11.5f, color = pal.mutedForeground, lineHeight = 15f)
            if (t.estimated) Txt("Ahol nem volt mérés (kikapcsolt megosztás), a távolság légvonalban számít.", size = 11f, color = pal.mutedForeground, lineHeight = 15f)
        }
    }
}
