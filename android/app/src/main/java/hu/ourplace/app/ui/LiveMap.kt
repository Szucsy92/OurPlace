// ══════════════════════════════════════════════════════════════════════════════
// LiveMap.kt — Élő térkép
//
// MapLibre térkép: jelölők, nyomvonalak, rögzített útvonalak, gyalogút, követő kamera, elmosott háttér, téma
// szerinti színezés.
//
// Részei:
//   • Kérés-típusok és állandók
//   • Térképszínek, applyMapContrast (sötétben és világosban is a téma árnyalatában: darkMapColors / lightMapColors)
//   • addHighwayLayers – autópályák / gyorsforgalmi utak kiemelése útszám-táblákkal
//   • rememberMapView / BlurredBackdrop
//   • MState – jelölő-állapot
//   • Forgalmi szakaszok színezése az útvonalon (narancs / piros)
//   • Műholdkép (MapTiler / Esri), hazai légifotó, Google-műholdkép (Map Tiles API)
//   • LiveMap
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.content.Context
import android.graphics.*
import android.os.Build
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.data.lookupFootRoute
import hu.ourplace.app.domain.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng as MLatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.setCameraMoving
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.layers.*
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import kotlin.math.abs
import kotlin.math.roundToInt

// ───────── Kérés-típusok és állandók ─────────
data class MapPerson(
    val id: String, val name: String, val avatar: String?, val color: String, val points: List<TrackPoint>, val isSelf: Boolean = false,
    val heading: Double? = null, val battery: Int? = null, val stoppedSince: Long? = null, val speed: Double? = null,
    val meeting: Boolean = false,   // „Találjanak el hozzám” be van kapcsolva nála
    val navLine: List<LatLng> = emptyList(),   // navigációs útvonala: az előrejelzés ezen halad
    val measuredAt: Long? = null,              // mérés ideje a küldő óráján (a késés-ingadozás kiszűréséhez)
    val online: Boolean = true,
    val place: hu.ourplace.app.domain.PlaceVisit? = null,
    /** Tartózkodás: a mostani (bármely helyen) és az előző (honnan, mettől meddig). */
    val stay: hu.ourplace.app.domain.StayInfo? = null, val prevStay: hu.ourplace.app.domain.StayInfo? = null,
    /** Autóban ül (még nem állt vissza gyalogosra, nem érkezett meg): a jelölő az útra kerül. */
    val car: Boolean = false,
)
/** Követési kérés: kit kövessen a kamera (az n növelése ugyanarra is új repülést indít). */
class FollowReq(val id: String, val request: Int)
/** Egyszeri odaugrás egy személyre (követés nélkül): ugyanaz a lágy kameramozgás, mint a követésnél, de utána nem követ. */
class FocusReq(val id: String, val n: Int)
/** Az úthálózaton számolt gyalogút (csak a felhasználó kérésére töltődik le). */
private class RoadRoute(val forId: String, val from: LatLng, val to: LatLng, val coords: List<LatLng>, val meters: Double, val at: Long)
/**
 * Navigáció a térképen: a tervező változatai (`routes`, kiválasztott: `selected`), az aktív útvonal (`active`, a még
 * hátralévő rész `activeFrom` ponttól), a megállók, a szobatársak navigációja (szín → útvonal + úticél), és a kamera
 * illesztése (`fitN` változásakor; `bottomFrac`: a térkép alsó része, amit a tervező lap takar).
 */
class NavMap(val routes: List<NavRoute> = emptyList(), val selected: Int = 0, val active: NavRoute? = null, val activeFrom: Int = 0,
             val stops: List<Waypoint> = emptyList(), val peers: List<Pair<String, PeerNav>> = emptyList(), val fitN: Int = 0, val bottomFrac: Float = 0f,
             /** Navigáció közben az útvonal iránya a pozíciónál (fok): menetirányos térképnél ez forgatja a kamerát (stabilabb, mint az iránytű). */
             val bearing: Double? = null,
             /** A betanítás alatt megtett út (a tanítás színével rajzolva). */
             val train: List<LatLng> = emptyList(),
             /** Manőver-zoom 0…1 (domain/Nav.kt maneuverZoomWeight): lineárisan nő a manőver pontjáig, utána lineárisan csökken. */
             val maneuverZoom: Double = 0.0,
             /** Fix sebességmérők az útvonalon (kamera-piktogram a térképen). */
             val cams: List<RouteCamera> = emptyList(),
             /** Forgalmi események a megjelenített (aktív / kiválasztott) útvonalon: az érintett szakaszok narancs / piros színnel. */
             val jams: List<RouteIncident> = emptyList())

/** Bekarikázott kamera-piktogram (fehér korong, piros gyűrű, sötét fényképezőgép), a kijelző sűrűségéhez méretezve. */
private fun cameraIcon(d: Float): android.graphics.Bitmap {
    val s = (32 * d).toInt()
    val bmp = android.graphics.Bitmap.createBitmap(s, s, android.graphics.Bitmap.Config.ARGB_8888)
    bmp.density = (160 * d).toInt()
    val c = android.graphics.Canvas(bmp); val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG); val r = s / 2f
    val dark = 0xFF1A1A1A.toInt(); val white = 0xFFFFFFFF.toInt()
    p.style = android.graphics.Paint.Style.FILL; p.color = white; c.drawCircle(r, r, r - 1f * d, p)
    p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 3f * d; p.color = 0xFFE5243B.toInt(); c.drawCircle(r, r, r - 2.5f * d, p)
    p.style = android.graphics.Paint.Style.FILL; p.color = dark
    val bw = s * 0.5f; val bh = s * 0.32f; val l = r - bw / 2; val t = r - bh / 2 + s * 0.03f
    c.drawRoundRect(android.graphics.RectF(l, t, l + bw, t + bh), 2.5f * d, 2.5f * d, p)
    c.drawRoundRect(android.graphics.RectF(l + bw * 0.14f, t - s * 0.07f, l + bw * 0.46f, t + 2f * d), 1.5f * d, 1.5f * d, p)
    p.color = white; c.drawCircle(r, t + bh / 2, bh * 0.31f, p)
    p.color = dark; c.drawCircle(r, t + bh / 2, bh * 0.16f, p)
    return bmp
}

/** Szín → „#RRGGBB” (a térképstílus kifejezéseihez). */
private fun hex(c: androidx.compose.ui.graphics.Color) = String.format("#%06X", 0xFFFFFF and c.toArgb())
/** GeoJSON LineString a pontokból. */
private fun line(pts: List<LatLng>) = JSONObject().put("type", "LineString").put("coordinates", JSONArray(pts.map { JSONArray(listOf(it.lng, it.lat)) }))
/** GeoJSON Point. */
private fun pointGeom(lat: Double, lng: Double) = JSONObject().put("type", "Point").put("coordinates", JSONArray(listOf(lng, lat)))
/** GeoJSON FeatureCollection szövegként (a térképforrásokhoz). */
private fun fc(feats: List<JSONObject>) = JSONObject().put("type", "FeatureCollection").put("features", JSONArray(feats)).toString()

/** A térképablak kamerája: a háttérben lévő elmosott (zárt) térkép ezt követi. */
class SharedCamera { var lat by mutableDoubleStateOf(47.4979); var lng by mutableDoubleStateOf(19.0402); var zoom by mutableDoubleStateOf(12.0); var bearing by mutableDoubleStateOf(0.0) }

const val MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/dark"   // ugyanaz a stílus, mint a webes verzióban; a színeket a téma szerint átszínezzük
private const val FOCUS_ZOOM = 15.6
private const val FOLLOW_RESUME_MS = 4000L
// Dinamikus követési zoom időállandói (kisebb = gyorsabb). Eredeti értékek: 3000 / 20000 / 1200 ms.
private const val ZOOM_SPEED_UP_MS = 111.0      // gyorsuláskor ennyi alatt követi a simított sebesség a valóságot
private const val ZOOM_SPEED_DOWN_MS = 556.0    // lassuláskor / megállásnál lassabban, hogy a piros lámpánál ne ugorjon közelre
private const val ZOOM_EASE_MS = 39.0           // a kamera zoomja ennyi időállandóval éri el a célzoomot
private const val TRAIL_GAP_MS = 30_000L   // ennél hosszabb mérés nélküli szakaszt nem kötünk össze egyenes vonallal
/** A nyomvonal darabolása: nagy időbeli vagy térbeli ugrásnál új szakasz kezdődik (nem húzunk vonalat a szakadáson át). */
private fun trailSegments(pts: List<TrackPoint>): List<List<TrackPoint>> {
    val out = ArrayList<List<TrackPoint>>(); var cur = ArrayList<TrackPoint>()
    for (p in pts) { if (cur.isNotEmpty() && p.t - cur.last().t > TRAIL_GAP_MS) { if (cur.size > 1) out.add(cur); cur = ArrayList() }; cur.add(p) }
    if (cur.size > 1) out.add(cur)
    return out
}
private const val LABEL_SCALE = 1.25f
private const val LABEL_HALO_WIDTH = 2f

// ───────── Térképszínek (styles.css --map-*) ─────────
private class MapColors(val bg: String, val water: String, val building: String, val buildingEdge: String, val road: String, val roadMajor: String,
                        val roadCasing: String, val park: String, val label: String, val halo: String)
/**
 * Sötét térkép a téma árnyalatában ([h] OKLCH fok): a korábbi indigó alap világossága és kontrasztja marad (feliratok ~13,7:1),
 * csak az árnyalat követi a témát; víz és park természetes színben.
 */
private fun darkMapColors(h: Float) = MapColors(
    hex(oklch(.257f, .028f, h)), "#214a60", hex(oklch(.372f, .045f, h)), hex(oklch(.54f, .05f, h)),
    hex(oklch(.575f, .04f, h)), hex(oklch(.737f, .10f, h)), hex(oklch(.223f, .028f, h)), "#28433c",
    hex(oklch(.957f, .012f, h)), hex(oklch(.223f, .028f, h)))
/**
 * Világos térkép a téma árnyalatában ([h] OKLCH fok, a Palette.hue): tompított föld (≈ a felület háttere), az utak csak
 * kicsit világosabbak (nem vakító fehérek), víz és park természetes színben, feliratok sötétek, de nem feketék.
 */
private fun lightMapColors(h: Float) = MapColors(
    hex(oklch(.86f, .018f, h)), hex(oklch(.78f, .045f, 225f)), hex(oklch(.82f, .02f, h)), hex(oklch(.72f, .026f, h)),
    hex(oklch(.915f, .01f, h)), hex(oklch(.86f, .05f, h)), hex(oklch(.76f, .018f, h)), hex(oklch(.83f, .045f, 145f)),
    hex(oklch(.33f, .03f, h)), hex(oklch(.885f, .012f, h)))

private val baseTextSize = HashMap<String, Any?>()

/** Tömbök átalakítása JSON-tömbbé (a stílus-kifejezések másolásához). */
private fun toJson(o: Any?): Any? = when (o) { is Array<*> -> JSONArray().also { a -> o.forEach { a.put(toJson(it)) } }; else -> o }
/** A térkép feliratainak nagyítása (a betűméret-kifejezés minden lépcsőjén). */
private fun scaleTextSize(size: Any?, k: Float): Any? {
    if (size is Number) return size.toFloat() * k
    if (size is JSONArray) {
        val op = size.optString(0)
        val out = JSONArray()
        for (i in 0 until size.length()) {
            val x = size.get(i)
            val scale = when { op.startsWith("interpolate") -> i >= 4 && i % 2 == 0; op == "step" -> i >= 2 && i % 2 == 0; else -> false }
            out.put(if (scale) scaleTextSize(x, k) else x)
        }
        return out
    }
    return size
}

/** A webes applyMapContrast portja: víz, épületek, parkok, utak, feliratok átszínezése a téma szerint ([hue]: az alap árnyalata); feliratok +25%. */
fun applyMapContrast(style: Style, dark: Boolean, hue: Float = 0f) {
    val c = if (dark) darkMapColors(hue) else lightMapColors(hue)
    for (layer in style.layers) {
        val id = layer.id
        runCatching {
            when (layer) {
                is BackgroundLayer -> layer.setProperties(backgroundColor(c.bg))
                is FillLayer -> {
                    if (id == CTX_TOWN) layer.setProperties(fillColor(townColor(dark, hue)))
                    if (id == CTX_WOOD) layer.setProperties(fillColor(c.park))
                    if (id == "water") layer.setProperties(fillColor(c.water))
                    if (id == "building") layer.setProperties(fillColor(c.building), fillOutlineColor(c.buildingEdge), fillOpacity(1f))
                    if (id == "landuse_park" || id == "landcover_wood") layer.setProperties(fillColor(c.park))
                }
                is LineLayer -> if (id == CTX_ROADS) layer.setProperties(lineColor(c.road))
                else if (id.startsWith("highway_") || id.startsWith("road_"))
                    layer.setProperties(lineColor(if (id.contains("casing")) c.roadCasing else if (id.contains("major") || id.contains("motorway")) c.roadMajor else c.road), lineOpacity(1f))
                is SymbolLayer -> if (!layer.textField.isNull) {
                    layer.setProperties(textColor(c.label), textHaloColor(c.halo), textHaloWidth(LABEL_HALO_WIDTH))
                    if (!baseTextSize.containsKey(id)) {
                        val ts = layer.textSize
                        baseTextSize[id] = if (ts.isExpression) JSONArray(toJson(ts.expression!!.toArray()).toString()) else if (ts.isValue) ts.value else null
                    }
                    when (val scaled = scaleTextSize(baseTextSize[id], LABEL_SCALE)) {
                        is Float -> layer.setProperties(textSize(scaled))
                        is JSONArray -> layer.setProperties(textSize(Expression.raw(scaled.toString())))
                    }
                }
                else -> {}
            }
        }
    }
}

// ───────── Utak a téma színében ─────────
/** Az utak színei a téma kiemelő színének árnyalataiból: autópálya = maga a szín, gyorsforgalmi = világosabb, főutak = tompított. */
class RoadTint(val motorway: String, val trunk: String, val major: String, val casing: String, val shieldText: String)

/** Az utak színezése a téma elsődleges színéből (sötét / világos térképen eltérő keveréssel); [hue]: a térkép alapjának árnyalata. */
fun roadTint(primary: androidx.compose.ui.graphics.Color, dark: Boolean, hue: Float): RoadTint {
    /** Két szín keverése (t: 0..1). */
    fun lerp(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t)
    val white = androidx.compose.ui.graphics.Color.White; val black = androidx.compose.ui.graphics.Color.Black
    return if (dark) RoadTint(hex(primary), hex(lerp(primary, white, .38f)), hex(lerp(primary, oklch(.257f, .028f, hue), .42f)), "#0B0F14", "#0B0F14")
    else RoadTint(hex(lerp(primary, black, .08f)), hex(lerp(primary, white, .30f)), hex(lerp(primary, white, .45f)), hex(lerp(primary, black, .55f)), "#FFFFFF")
}

/** A térkép saját útrétegei (régen lila) és a kiemelő rétegek átszínezése; témaváltáskor a stílus újratöltése nélkül is. */
fun applyRoadTint(style: Style, t: RoadTint) {
    for (layer in style.layers) runCatching {
        val id = layer.id
        if (layer is LineLayer && (id.startsWith("highway_") || id.startsWith("road_")) && !id.contains("casing")) when {
            id.contains("motorway") -> layer.setProperties(lineColor(t.motorway))
            id.contains("major") -> layer.setProperties(lineColor(t.major))
        }
    }
    (style.getLayer("hw-motorway") as? LineLayer)?.setProperties(lineColor(t.motorway))
    (style.getLayer("hw-trunk") as? LineLayer)?.setProperties(lineColor(t.trunk))
    (style.getLayer("hw-motorway-casing") as? LineLayer)?.setProperties(lineColor(t.casing))
    (style.getLayer("hw-trunk-casing") as? LineLayer)?.setProperties(lineColor(t.casing))
    (style.getLayer("hw-ref") as? SymbolLayer)?.setProperties(textColor(t.shieldText),
        textHaloColor(Expression.switchCase(Expression.eq(get("class"), Expression.literal("motorway")), Expression.literal(t.motorway), Expression.literal(t.trunk))))
    (style.getLayer("nav-ref") as? SymbolLayer)?.setProperties(textColor(t.shieldText))
}

// ───────── Autópályák és gyorsforgalmi utak kiemelése ─────────
/**
 * Az autópályák (M0, M5, M7…) és a gyorsforgalmi / főutak (trunk, pl. a 8-as 2×2 sávos szakaszai) jól látható,
 * borostyánszínű vonalat kapnak, rajtuk táblaszerűen az útszám. A vonalak a stílus saját út-rétegei fölé kerülnek
 * (különben azok eltakarják), a táblák a legfelső rétegbe.
 */
fun addHighwayLayers(style: Style, dark: Boolean) {
    if (style.getSource("openmaptiles") == null || style.getLayer("hw-motorway") != null) return
    // A stílus saját útvonalai fölé (különben azok lilán eltakarják), de a feliratok alá: a legfelső út-réteg után, sorban
    var anchor = style.layers.lastOrNull { it is LineLayer && (it.id.startsWith("highway_") || it.id.startsWith("road_")) }?.id
    val below = style.layers.firstOrNull { it is SymbolLayer }?.id
    /** Réteg hozzáadása a feliratok alá (ha már létezik, kihagyja). */
    fun add(l: Layer) {
        val a = anchor
        when { a != null -> style.addLayerAbove(l, a); below != null -> style.addLayerBelow(l, below); else -> style.addLayer(l) }
        anchor = l.id
    }
    val mw = if (dark) "#F5B942" else "#E8921A"; val tr = if (dark) "#D9C08A" else "#C9A24E"; val cas = if (dark) "#1A1205" else "#7A5410"
    /** Nagyításfüggő vonalvastagság (exponenciális átmenet a megadott lépcsők között). */
    fun w(vararg zw: Pair<Float, Float>) = Expression.interpolate(Expression.exponential(1.4f), Expression.zoom(), *zw.map { Expression.stop(it.first, it.second) }.toTypedArray())
    val isLine = Expression.eq(Expression.geometryType(), Expression.literal("LineString"))
    add(LineLayer("hw-trunk-casing", "openmaptiles").withSourceLayer("transportation").withFilter(Expression.all(isLine, Expression.eq(get("class"), Expression.literal("trunk"))))
        .withProperties(lineColor(cas), lineOpacity(0.55f), lineWidth(w(5f to 1.8f, 7f to 2.6f, 9f to 3.4f, 12f to 6f, 16f to 14f)), lineCap("round"), lineJoin("round")).apply { minZoom = 5f })
    add(LineLayer("hw-trunk", "openmaptiles").withSourceLayer("transportation").withFilter(Expression.all(isLine, Expression.eq(get("class"), Expression.literal("trunk"))))
        .withProperties(lineColor(tr), lineWidth(w(5f to 1f, 7f to 1.6f, 9f to 2.2f, 12f to 4f, 16f to 10f)), lineCap("round"), lineJoin("round")).apply { minZoom = 5f })
    add(LineLayer("hw-motorway-casing", "openmaptiles").withSourceLayer("transportation").withFilter(Expression.all(isLine, Expression.eq(get("class"), Expression.literal("motorway"))))
        .withProperties(lineColor(cas), lineOpacity(0.6f), lineWidth(w(4f to 2.4f, 6f to 3.4f, 8f to 4.6f, 12f to 9f, 16f to 18f)), lineCap("round"), lineJoin("round")).apply { minZoom = 4f })
    add(LineLayer("hw-motorway", "openmaptiles").withSourceLayer("transportation").withFilter(Expression.all(isLine, Expression.eq(get("class"), Expression.literal("motorway"))))
        .withProperties(lineColor(mw), lineWidth(w(4f to 1.4f, 6f to 2.2f, 8f to 3f, 12f to 6f, 16f to 13f)), lineCap("round"), lineJoin("round")).apply { minZoom = 4f })
}

// ───────── Tájékozódás távolról (települések, utak, erdők) ─────────
private const val CTX_TOWN = "ctx-town"; private const val CTX_WOOD = "ctx-wood"; private const val CTX_ROADS = "ctx-roads"

/** A beépített terület színe: a háttérnél kicsit világosabb (sötét) / sötétebb (világos), a téma árnyalatában. */
private fun townColor(dark: Boolean, hue: Float) = if (dark) hex(oklch(.325f, .04f, hue)) else hex(oklch(.80f, .028f, hue))

/**
 * Kistávolságból is látszó tájékozódási rétegek (a stílus ezeket csak közelről rajzolja): a települések beépített területe
 * (lakó-, ipari, kereskedelmi terület) halvány foltként már 6-os nagyítástól, az erdők (pl. Bakony) 7-estől, a fő- és
 * mellékutak (primary, secondary, tertiary) 7-estől vékony vonallal, és a településnevek (város 6-tól, kisváros 8-tól,
 * falu 10-től) a felirat-rétegek tetején. Az utak alá kerülnek (a feliratok kivételével), a színek a téma szerint.
 */
fun addContextLayers(style: Style, dark: Boolean, hue: Float) {
    if (style.getSource("openmaptiles") == null || style.getLayer(CTX_TOWN) != null) return
    val c = if (dark) darkMapColors(hue) else lightMapColors(hue)
    val firstRoad = style.layers.firstOrNull { it is LineLayer && (it.id.startsWith("highway_") || it.id.startsWith("road_")) }?.id
    /** A stílus útrétegei alá (a víz és a park fölé), ha van ilyen; különben a feliratok alá. */
    fun under(l: Layer) { val a = firstRoad ?: style.layers.firstOrNull { it is SymbolLayer }?.id; if (a != null) style.addLayerBelow(l, a) else style.addLayer(l) }
    /** Osztály-szűrő (class mező a felsoroltak egyike). */
    fun cls(vararg v: String) = Expression.any(*v.map { Expression.eq(get("class"), Expression.literal(it)) }.toTypedArray())
    /** Nagyításfüggő érték (lineáris átmenet a lépcsők között). */
    fun z(vararg zv: Pair<Float, Float>) = Expression.interpolate(Expression.linear(), Expression.zoom(), *zv.map { Expression.stop(it.first, it.second) }.toTypedArray())
    under(FillLayer(CTX_TOWN, "openmaptiles").withSourceLayer("landuse")
        .withFilter(cls("residential", "suburb", "quarter", "neighbourhood", "commercial", "industrial", "retail"))
        .withProperties(fillColor(townColor(dark, hue)), fillOpacity(z(6f to 0.95f, 13f to 0.75f, 15f to 0.35f))).apply { minZoom = 6f })
    if (style.getLayer("landcover_wood") == null)
        under(FillLayer(CTX_WOOD, "openmaptiles").withSourceLayer("landcover").withFilter(cls("wood", "forest"))
            .withProperties(fillColor(c.park), fillOpacity(z(7f to 0.55f, 12f to 0.4f))).apply { minZoom = 7f })
    val isLine = Expression.eq(Expression.geometryType(), Expression.literal("LineString"))
    under(LineLayer(CTX_ROADS, "openmaptiles").withSourceLayer("transportation").withFilter(Expression.all(isLine, cls("primary", "secondary", "tertiary")))
        .withProperties(lineColor(c.road), lineWidth(z(7f to 0.6f, 9f to 1f, 11f to 1.6f, 13f to 2.4f)), lineOpacity(z(7f to 0.85f, 13f to 1f, 14f to 0f)),
            lineCap("round"), lineJoin("round")).apply { minZoom = 7f; maxZoom = 14f })
    // Településnevek legfelülre (az egyezőket a felirat-ütközés kiszűri a stílus saját feliratai közül)
    for ((cl, minZ, size) in listOf(Triple("city", 6f, 16f), Triple("town", 8f, 14f), Triple("village", 10f, 12.5f))) {
        if (style.getLayer("ctx-place-$cl") != null) continue
        style.addLayer(SymbolLayer("ctx-place-$cl", "openmaptiles").withSourceLayer("place").withFilter(cls(cl))
            .withProperties(textField(Expression.coalesce(get("name:hu"), get("name"))), textFont(arrayOf(if (cl == "village") "Noto Sans Regular" else "Noto Sans Bold")),
                textSize(z(minZ to size, minZ + 4f to size * 1.25f)), textColor(c.label), textHaloColor(c.halo), textHaloWidth(LABEL_HALO_WIDTH),
                textMaxWidth(8f), textPadding(4f), textAllowOverlap(false))
            .apply { minZoom = minZ; maxZoom = 15f })
    }
}

// ───────── Forgalom színei az útvonalon ─────────
/** Lassabb haladás (kisebb dugó, sávlezárás, útépítés). */
private const val JAM_SLOW_HEX = "#FF9500"
/** Álló sor (dugó, baleset, útlezárás). */
private const val JAM_STOP_HEX = "#E5243B"

// ───────── Műholdas kép ─────────
private const val SAT_SOURCE = "sat"; private const val SAT_LAYER = "sat-layer"
/**
 * Elsődleges forrás: MapTiler műholdkép (kulccsal; sok helyen egészen közelig éles, 512 px-es csempék, 22-es szintig).
 * Tartalék: Esri World Imagery (kulcs nélkül) – ha nincs MapTiler-kulcs, vagy a MapTiler elutasítja (kulcs, keret).
 * A forrást fel kell tüntetni: a térkép alján kiírjuk ([satAttribution]).
 */
// A MapTiler TileJSON szerint a csempecím kiterjesztés nélküli ({z}/{x}/{y}?key=), 512 px-es („scale 2”), 22-es szintig
private const val MT_TILES = "https://api.maptiler.com/tiles/satellite-v2/{z}/{x}/{y}?key="
/** A kulcs ellenőrzése a TileJSON-nal (kicsi, és pontosan megmondja, érvényes-e a kulcs). */
private const val MT_TILEJSON = "https://api.maptiler.com/tiles/satellite-v2/tiles.json?key="
private const val MT_ATTRIBUTION = "MapTiler"
/** A használt MapTiler-kulcs (üres: Esri). */
@Volatile private var satKey = ""
/** A térkép alján kiírt forrásmegjelölés (a használt forrás szerint). */
val satAttribution = mutableStateOf(SAT_ATTRIBUTION)
/** A MapTiler-kulcs ellenőrzése: kulcs → (érvényes-e, mikor néztük). */
private val mtChecked = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()

/**
 * Használható-e a MapTiler a kulccsal: a TileJSON lekérése; 200 → igen, 401/403/429 → nem (kulcs hibás, keret elfogyott),
 * hálózati hiba → a korábbi eredmény (vagy igen). Félóránként újra (a keret közben újra feltöltődhet).
 */
fun mapTilerUsable(key: String): Boolean {
    if (key.isBlank()) return false
    mtChecked[key]?.let { (ok, at) -> if (System.currentTimeMillis() - at < 30 * 60_000L) return ok }
    val code = runCatching {
        val c = java.net.URL(MT_TILEJSON + key).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 8000; c.setRequestProperty("User-Agent", hu.ourplace.app.data.USER_AGENT)
        try { c.responseCode } finally { c.disconnect() }
    }.getOrNull() ?: return mtChecked[key]?.first ?: true
    val ok = code == 200
    mtChecked[key] = ok to System.currentTimeMillis()
    return ok
}

/** A forrás váltása (MapTiler-kulcs vagy üres = Esri); bekapcsolt módban a forrás újraépül. */
fun setSatelliteProvider(style: Style, key: String) {
    if (key == satKey) return
    satKey = key
    satAttribution.value = if (key.isNotBlank()) MT_ATTRIBUTION else SAT_ATTRIBUTION
    if (style.getSource(SAT_SOURCE) == null) return
    style.removeLayer(SAT_LAYER); style.removeSource(SAT_SOURCE)
    applySatellite(style, true)
}

// ───────── Hazai légifotó (FÖMI / Lechner, archív) ─────────
private const val ORTO_A = "orto-a"; private const val ORTO_B = "orto-b"
/**
 * A FÖMI (ma Lechner Tudásközpont) archív, 10 évnél régebbi ortofotói – a törvény szerint díjmentesen hozzáférhetők –, az
 * OpenStreetMap Magyarország csempeszerveréről: alul a 2016-os országos (40 cm/pixel, 18-as szintig), fölötte a lombtalan
 * 20 cm/pixeles sorozat (19-es szintig), ahol van (ahol nincs, átlátszik az alsó). A legélesebb elérhető kép, de régi
 * (2015–2016): az azóta épült házak hiányozhatnak.
 */
private const val ORTO_A_TILES = "https://orto1.tile.openstreetmap.hu/fomi_2016/{z}/{x}/{y}.webp"
private const val ORTO_B_TILES = "https://orto1.tile.openstreetmap.hu/fomi_2015-2020_lombtalan_20cm/{z}/{x}/{y}.webp"
/** A légifotó forrásmegjelölése. */
const val ORTO_ATTRIBUTION = "FÖMI/Lechner"

/** A légifotó be/ki (a műholdképpel azonos helyre: a felületek fölé, az utak alá); a kisebb utak áttetszőbbek. */
fun applyOrtho(style: Style, on: Boolean) {
    if (on && style.getSource(ORTO_A) == null) {
        val firstRoad = style.layers.firstOrNull { it is LineLayer && (it.id.startsWith("highway_") || it.id.startsWith("road_")) }?.id
            ?: style.layers.firstOrNull { it is SymbolLayer }?.id
        style.addSource(RasterSource(ORTO_A, TileSet("2.1.0", ORTO_A_TILES).apply { maxZoom = 18f; attribution = ORTO_ATTRIBUTION }, 256))
        style.addSource(RasterSource(ORTO_B, TileSet("2.1.0", ORTO_B_TILES).apply { maxZoom = 19f; attribution = ORTO_ATTRIBUTION }, 256))
        val a = RasterLayer("$ORTO_A-layer", ORTO_A).withProperties(rasterFadeDuration(200f))
        val b = RasterLayer("$ORTO_B-layer", ORTO_B).withProperties(rasterFadeDuration(200f)).apply { minZoom = 15f }
        if (firstRoad != null) { style.addLayerBelow(a, firstRoad); style.addLayerBelow(b, firstRoad) } else { style.addLayer(a); style.addLayer(b) }
    }
    for (id in listOf("$ORTO_A-layer", "$ORTO_B-layer")) style.getLayer(id)?.setProperties(visibility(if (on) Property.VISIBLE else Property.NONE))
}

/** Esri World Imagery (tartalék, kulcs nélkül). */
private const val SAT_TILES = "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
/**
 * Alapból ennél nagyobb nagyításon nem kérünk új csempét (a 17-es képet nagyítjuk tovább): vidéken a forrás 18–19-es szinten
 * gyakran csak „Map data not yet available” feliratú helyettesítő csempét ad. Ahol van élesebb kép, a [satProbe] feljebb engedi.
 */
private const val SAT_MAX_ZOOM = 17f
/** A legnagyobb szint, amit valaha kérünk (efölött mindig nagyítás). */
private const val SAT_TOP_ZOOM = 19
/** A forrás jelenlegi legnagyobb szintje (a terület szerint változik). */
@Volatile private var satMax = SAT_MAX_ZOOM
/** Hálózati hiba után eddig nem vizsgálunk. */
@Volatile private var satProbeFailUntil = 0L
/** A már megvizsgált területek (14-es csempe) legjobb szintje. */
private val satBest = java.util.concurrent.ConcurrentHashMap<String, Int>()

/** Egy csempe letöltése (bájtok; üres, ha a szerver nem adott képet, pl. 404), vagy null hálózati hibánál. */
private fun satTile(z: Int, x: Int, y: Int): ByteArray? = runCatching {
    val c = java.net.URL(SAT_TILES.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y")).openConnection() as java.net.HttpURLConnection
    c.connectTimeout = 6000; c.readTimeout = 8000; c.setRequestProperty("User-Agent", hu.ourplace.app.data.USER_AGENT)
    try { if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else ByteArray(0) } finally { c.disconnect() }
}.getOrNull()

/**
 * Milyen részletes kép van a pont körül: a 19-es, majd a 18-as szinten két szomszédos csempét tölt le; ha a kettő
 * bájtra azonos, az a helyettesítő („nincs adat”) kép (valódi felvétel sosem egyezik), különben ott van éles kép.
 * Eredmény: 19, 18 vagy 17; területenként (14-es csempe) egyszer, gyorsítótárazva.
 */
fun satProbe(lat: Double, lng: Double): Int {
    /** A pontot tartalmazó csempe x, y a [z] szinten. */
    fun tile(z: Int): Pair<Int, Int> {
        val n = 1 shl z; val x = ((lng + 180) / 360 * n).toInt()
        val r = Math.toRadians(lat); val y = ((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * n).toInt()
        return x to y
    }
    val key = tile(14).let { "${it.first}/${it.second}" }
    satBest[key]?.let { return it }
    if (System.currentTimeMillis() < satProbeFailUntil) return satMax.toInt()
    var best = SAT_MAX_ZOOM.toInt()
    for (z in SAT_TOP_ZOOM downTo 18) {
        val (x, y) = tile(z)
        // Hálózati hiba: nem jegyezzük meg, de fél percig nem próbáljuk újra
        val a = satTile(z, x, y) ?: run { satProbeFailUntil = System.currentTimeMillis() + 30_000; return satMax.toInt() }
        val b = satTile(z, x + 1, y) ?: run { satProbeFailUntil = System.currentTimeMillis() + 30_000; return satMax.toInt() }
        if (!a.contentEquals(b)) { best = z; break }
    }
    satBest[key] = best
    return best
}

/** A forrás legnagyobb szintjének váltása (a forrás újraépítésével); csak bekapcsolt műholdas módban. */
fun setSatelliteMaxZoom(style: Style, z: Int) {
    if (z.toFloat() == satMax) return
    satMax = z.toFloat()
    if (satKey.isNotBlank()) return                              // MapTiler: nincs helyettesítő kép, nem kell
    if (style.getSource(SAT_SOURCE) == null) return
    style.removeLayer(SAT_LAYER); style.removeSource(SAT_SOURCE)
    applySatellite(style, true)
}
/** A műholdas kép forrásmegjelölése (a térkép alján, bekapcsolt módban: csak a szolgáltató). */
const val SAT_ATTRIBUTION = "Esri"

/**
 * Műholdas mód be/ki: a kép a felületek (víz, épület, településfolt) fölé és az utak alá kerül, így az utak, útszámok,
 * feliratok és jelölők rajta maradnak (a kisebb utak áttetszőbbek: [dimRoads]). Kikapcsolva csak elrejtjük
 * (nem töltünk csempét). Stílus-újratöltés után újra meg kell hívni.
 */
fun applySatellite(style: Style, on: Boolean) {
    if (on && style.getSource(SAT_SOURCE) == null) {
        // (a kép az utak alá kerül; a légifotó-réteg ugyanoda – egyszerre csak az egyik látszik)
        val key = satKey
        style.addSource(if (key.isNotBlank()) RasterSource(SAT_SOURCE, TileSet("2.1.0", MT_TILES + key).apply { maxZoom = 22f; attribution = MT_ATTRIBUTION }, 512)
                        else RasterSource(SAT_SOURCE, TileSet("2.1.0", SAT_TILES).apply { maxZoom = satMax; attribution = SAT_ATTRIBUTION }, 256))
        val firstRoad = style.layers.firstOrNull { it is LineLayer && (it.id.startsWith("highway_") || it.id.startsWith("road_")) }?.id
            ?: style.layers.firstOrNull { it is SymbolLayer }?.id
        val l = RasterLayer(SAT_LAYER, SAT_SOURCE).withProperties(rasterFadeDuration(200f))
        if (firstRoad != null) style.addLayerBelow(l, firstRoad) else style.addLayer(l)
    }
    style.getLayer(SAT_LAYER)?.setProperties(visibility(if (on) Property.VISIBLE else Property.NONE))
}

/**
 * Kép (műhold / légifotó) fölött a kisebb utak áttetszőbbek (a kép a lényeg), és a rajzolt épületek eltűnnek: a kép maga
 * mutatja a házakat, a térkép (OSM) épületei pedig a képhez képest gyakran néhány méterrel el vannak tolódva (a képek
 * illesztése forrásonként eltér). Kép nélkül minden teljes erővel.
 */
fun dimRoads(style: Style, on: Boolean) {
    for (layer in style.layers) runCatching {
        val id = layer.id
        if (id.startsWith("building") && (layer is FillLayer || layer is FillExtrusionLayer))
            layer.setProperties(visibility(if (on) Property.NONE else Property.VISIBLE))
        if (layer is LineLayer && (id.startsWith("highway_") || id.startsWith("road_") || id == "ctx-roads") && !id.contains("motorway") && !id.contains("major"))
            layer.setProperties(lineOpacity(if (on) 0.55f else 1f))
    }
}

// ───────── Google műholdkép (Map Tiles API) ─────────
private const val G_SOURCE = "gsat"; private const val G_LAYER = "gsat-layer"
/**
 * A Google 2D-csempék: előbb munkamenet (createSession: műholdkép + a Google saját út- és névrétege, nagy felbontás),
 * azzal a csempék. A Google feltételei szerint a képére nem rajzolunk más térkép útjait: Google-módban az alaptérkép
 * (OSM) rétegei rejtve vannak ([hideBaseMap]), az útvonal, a jelölők és a navigáció fölötte maradnak.
 */
private const val G_SESSION = "https://tile.googleapis.com/v1/createSession?key="
private const val G_TILES = "https://tile.googleapis.com/v1/2dtiles/{z}/{x}/{y}?session="
/** A látott terület forrásmegjelölése (a Google feltételei szerint kötelező kiírni). */
private const val G_VIEWPORT = "https://tile.googleapis.com/tile/v1/viewport?session="
/** A munkamenet beállításai: műholdkép, rajta a Google út- és névrétege, magyar feliratok, nagy felbontású csempék. */
private const val G_SESSION_BODY = """{"mapType":"satellite","layerTypes":["layerRoadmap"],"language":"hu-HU","region":"HU","scale":"scaleFactor2x","highDpi":true}"""
/** Elutasítás (kulcs, napi keret) után ennyi ideig nem próbáljuk: addig a MapTiler megy. */
private const val G_RETRY_MS = 30 * 60_000L
/** Kulcs → (munkamenet, meddig használható); null munkamenet: elutasítva, addig ne próbáljuk. */
private val gSessions = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, Long>>()
/** A jelenleg betöltött csempecím (váltáskor a forrás újraépül). */
@Volatile private var gUrl: String? = null
/** Él-e most a Google-kép (a térkép alján ilyenkor a [googleAttribution] látszik). */
val googleActive = mutableStateOf(false)
/** A Google-kép kötelező forrásmegjelölése: „Google” és a látott terület képszolgáltatói (a Google adja meg). */
val googleAttribution = mutableStateOf("Google")
/** Google-módban elrejtett alaptérkép-rétegek eredeti láthatósága (visszakapcsoláskor ezt állítjuk vissza). */
private val gHidden = mutableMapOf<String, String>()

/** Egy HTTP-kérés: (kód, válaszszöveg), vagy null hálózati hibánál. */
private fun gHttp(url: String, body: String? = null): Pair<Int, String?>? = runCatching {
    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
    c.connectTimeout = 6000; c.readTimeout = 8000; c.setRequestProperty("User-Agent", hu.ourplace.app.data.USER_AGENT)
    if (body != null) { c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
    try { val code = c.responseCode; code to (if (code == 200) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() } } finally { c.disconnect() }
}.getOrNull()

/**
 * Google-munkamenet a kulccsal (gyorsítótárazva a lejárata előtt egy óráig). Null: nincs kulcs, a Google elutasította
 * (ilyenkor fél óráig nem próbáljuk), vagy nincs hálózat és korábbi munkamenet sem.
 */
fun googleSession(ctx: android.content.Context, key: String): String? {
    if (key.isBlank()) return null
    val now = System.currentTimeMillis()
    gSessions[key]?.let { (s, until) -> if (now < until) return s }
    // Elmentett munkamenet (újraindítás után is ugyanaz): így a csempék címe sem változik, és a tárolt csempék újra jók.
    // Csak az app indulása utáni első kérésnél: ha közben elvetettük (a Google nem adott vele képet), újat kérünk.
    val sp = ctx.getSharedPreferences(G_PREFS, android.content.Context.MODE_PRIVATE)
    val tag = key.hashCode().toString()
    if (!gSessions.containsKey(key) && sp.getString("key", null) == tag) {
        val s = sp.getString("session", null); val until = sp.getLong("until", 0L)
        if (s != null && now < until) { gSessions[key] = s to until; return s }
    }
    val (code, text) = gHttp(G_SESSION + key, G_SESSION_BODY) ?: return null
    if (code != 200) { gSessions[key] = null to now + G_RETRY_MS; return null }
    val o = runCatching { JSONObject(text ?: "") }.getOrNull() ?: return null
    val s = o.optString("session").ifBlank { null } ?: return null
    val exp = o.optString("expiry").toLongOrNull()?.times(1000) ?: (now + 86_400_000L)
    val until = (exp - 3_600_000L).coerceAtLeast(now + 10 * 60_000L)
    gSessions[key] = s to until
    sp.edit().putString("key", tag).putString("session", s).putLong("until", until).apply()
    return s
}

/** A Google-munkamenet tárolója (a munkamenet kb. két hétig érvényes). */
private const val G_PREFS = "gsat"
/**
 * A térkép csempetárolója (MapLibre): a már letöltött csempék (térkép, műholdkép) innen jönnek újra, amíg a szolgáltató
 * engedi (a Google a válaszában megadott ideig). Az alap 50 MB a nagy felbontású műholdképpel hamar betelne.
 */
private const val TILE_CACHE_BYTES = 400L * 1024 * 1024

/** A csempetároló méretének beállítása (egyszer, a térkép indításakor). */
fun setTileCache(ctx: android.content.Context) = runCatching {
    org.maplibre.android.offline.OfflineManager.getInstance(ctx).setMaximumAmbientCacheSize(TILE_CACHE_BYTES, null)
}

/**
 * Ad-e most képet a Google (egy csempe a pontnál): igen / nem (pl. elfogyott a napi keret – ilyenkor a munkamenetet
 * fél órára elvetjük, addig a MapTiler megy) / null (hálózati hiba).
 */
fun googleTileOk(key: String, session: String, lat: Double, lng: Double, zoom: Int): Boolean? {
    val n = 1 shl zoom; val x = ((lng + 180) / 360 * n).toInt()
    val r = Math.toRadians(lat); val y = ((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * n).toInt()
    val (code, _) = gHttp(G_TILES.replace("{z}", "$zoom").replace("{x}", "$x").replace("{y}", "$y") + session + "&key=" + key) ?: return null
    if (code == 200) return true
    gSessions[key] = null to System.currentTimeMillis() + G_RETRY_MS
    return false
}

/** A Google a látott területről: forrásmegjelölés (pl. „Műholdképek ©2026 Airbus, Maxar…”) és a középpontnál elérhető legnagyobb nagyítás. */
class GoogleView(val copyright: String?, val maxZoom: Int?)

/** A látott terület adatai a Google-től ([GoogleView]); null hibánál. */
fun googleViewport(key: String, session: String, zoom: Int, north: Double, south: Double, east: Double, west: Double): GoogleView? {
    val (code, text) = gHttp("$G_VIEWPORT$session&key=$key&zoom=$zoom&north=$north&south=$south&east=$east&west=$west") ?: return null
    if (code != 200) return null
    val o = runCatching { JSONObject(text ?: "") }.getOrNull() ?: return null
    // A legnagyobb nagyítás a középpontot tartalmazó téglalapok közül (ahol nincs ilyen részletes kép, ott a kisebb)
    val lat = (north + south) / 2; val lng = (east + west) / 2
    val rects = o.optJSONArray("maxZoomRects")
    var best: Int? = null
    if (rects != null) for (i in 0 until rects.length()) {
        val r = rects.optJSONObject(i) ?: continue
        if (lat <= r.optDouble("north") && lat >= r.optDouble("south") && lng <= r.optDouble("east") && lng >= r.optDouble("west")) {
            val z = r.optInt("maxZoom", -1); if (z > 0) best = maxOf(best ?: 0, z)
        }
    }
    return GoogleView(o.optString("copyright").ifBlank { null }, best)
}

/**
 * A Google-kép legnagyobb letöltött szintje: ennél jobban nagyítva a térkép a meglévő képet nagyítja tovább (nem
 * marad fekete, és nem kér nem létező csempét). A pontos értéket a látott területre a Google adja meg ([googleViewport]).
 */
@Volatile private var gMax = G_DEFAULT_MAX
/** Amíg a Google meg nem adja: ennyi szinten van biztosan kép (Magyarországon a városokban több is lehet). */
private const val G_DEFAULT_MAX = 19

/** Az adott nagyításnál letöltött csempeszint (a 256 képpontos csempék egy szinttel mélyebbről jönnek). */
private fun googleTileZoom(zoom: Double) = (zoom + 1).roundToInt()

/**
 * A Google-forrás legnagyobb szintjének váltása (a forrás újraépítésével; a tárolt csempék megmaradnak). Csak ha a mostani
 * nagyításnál ([zoom]) számít: különben követés közben, más-más részletességű területeken áthaladva a kép feleslegesen felvillanna.
 */
fun setGoogleMaxZoom(style: Style, z: Int, zoom: Double) {
    val zz = z.coerceIn(15, 22)
    if (zz == gMax || googleTileZoom(zoom) <= minOf(zz, gMax)) return
    gMax = zz
    if (style.getSource(G_SOURCE) == null) return
    style.removeLayer(G_LAYER); style.removeSource(G_SOURCE); gUrl = null
}

/** A réteg forrása (csak a vektoros rétegeknél van). */
private fun sourceOf(l: Layer): String? = when (l) {
    is LineLayer -> l.sourceId; is FillLayer -> l.sourceId; is SymbolLayer -> l.sourceId
    is FillExtrusionLayer -> l.sourceId; is CircleLayer -> l.sourceId; else -> null
}

/** Az alaptérkép (OSM) rétegeinek elrejtése / visszaállítása; az útra illesztés láthatatlan rétege marad. */
private fun hideBaseMap(style: Style, hide: Boolean) {
    if (hide) {
        for (l in style.layers) {
            if (l.id == SNAP_LAYER || sourceOf(l) != "openmaptiles") continue
            if (l.id !in gHidden) gHidden[l.id] = l.visibility.value ?: Property.VISIBLE
            l.setProperties(visibility(Property.NONE))
        }
    } else if (gHidden.isNotEmpty()) {
        for ((id, v) in gHidden) style.getLayer(id)?.setProperties(visibility(v))
        gHidden.clear()
    }
}

/**
 * Google-kép be (munkamenettel) / ki (null): bekapcsolva a kép a felületek fölé kerül, az alaptérkép rétegei rejtve.
 * Kikapcsoláskor az alaptérkép visszajön; utána a hívó a [dimRoads]-szal állítja be a kép nélküli állapotot.
 */
fun applyGoogle(style: Style, key: String, session: String?) {
    if (session == null) {
        style.getLayer(G_LAYER)?.setProperties(visibility(Property.NONE))
        hideBaseMap(style, false); googleActive.value = false
        return
    }
    val url = "$G_TILES$session&key=$key"
    if (style.getSource(G_SOURCE) != null && url != gUrl) { style.removeLayer(G_LAYER); style.removeSource(G_SOURCE) }
    if (style.getSource(G_SOURCE) == null) {
        style.addSource(RasterSource(G_SOURCE, TileSet("2.1.0", url).apply { maxZoom = gMax.toFloat(); attribution = "Google" }, 256))
        val firstRoad = style.layers.firstOrNull { it is LineLayer && (it.id.startsWith("highway_") || it.id.startsWith("road_")) }?.id
            ?: style.layers.firstOrNull { it is SymbolLayer }?.id
        val l = RasterLayer(G_LAYER, G_SOURCE).withProperties(rasterFadeDuration(200f))
        if (firstRoad != null) style.addLayerBelow(l, firstRoad) else style.addLayer(l)
    }
    gUrl = url
    style.getLayer(G_LAYER)?.setProperties(visibility(Property.VISIBLE))
    hideBaseMap(style, true); googleActive.value = true
}

// ───────── Útra illesztés (autóban) ─────────
const val SNAP_LAYER = "snap-roads"
/** Legfeljebb ennyire lévő útra illeszt (messzebb: parkoló, magánterület – marad a mért pont). */
private const val SNAP_MAX_M = 25.0

/** Láthatatlan réteg a gépjárművel járható utakból: ebből keresi az útra illesztés a legközelebbi utat (a megjelenített térképadatból, hálózat nélkül). */
fun addSnapLayer(style: Style) {
    if (style.getSource("openmaptiles") == null || style.getLayer(SNAP_LAYER) != null) return
    val isLine = Expression.any(Expression.eq(Expression.geometryType(), Expression.literal("LineString")), Expression.eq(Expression.geometryType(), Expression.literal("MultiLineString")))
    val car = Expression.any(*listOf("motorway", "trunk", "primary", "secondary", "tertiary", "minor", "service").map { Expression.eq(get("class"), Expression.literal(it)) }.toTypedArray())
    style.addLayer(LineLayer(SNAP_LAYER, "openmaptiles").withSourceLayer("transportation").withFilter(Expression.all(isLine, car))
        .withProperties(lineColor("#000000"), lineOpacity(0.01f), lineWidth(1f)).apply { minZoom = 12f })
}

/**
 * Autóban: a legközelebbi (≤ 25 m) útra illesztett pont, a megjelenített úthálózatból. Mozgás közben a haladási irányhoz illő út
 * előnyben (kereszteződésnél nem a keresztutcára ugrik). Null: nincs elég részletes térkép, nincs közeli út, vagy a pont nem látszik.
 */
private fun snapToRoad(m: MapLibreMap, lat: Double, lng: Double, heading: Double?, moving: Boolean): LatLng? {
    if (m.style?.getLayer(SNAP_LAYER) == null) return null
    val pt = m.projection.toScreenLocation(MLatLng(lat, lng))
    val mpp = m.projection.getMetersPerPixelAtLatitude(lat)
    if (mpp <= 0 || mpp > 8) return null
    val r = (SNAP_MAX_M / mpp).toFloat()
    val feats = runCatching { m.queryRenderedFeatures(RectF(pt.x - r, pt.y - r, pt.x + r, pt.y + r), SNAP_LAYER) }.getOrNull() ?: return null
    val kx = 111_320.0 * Math.cos(Math.toRadians(lat)); val ky = 111_320.0
    var best: LatLng? = null; var bestCost = Double.MAX_VALUE
    for (f in feats) {
        val g = runCatching { JSONObject(f.toJson()).getJSONObject("geometry") }.getOrNull() ?: continue
        val c = g.optJSONArray("coordinates") ?: continue
        val lines = when (g.optString("type")) { "LineString" -> listOf(c); "MultiLineString" -> (0 until c.length()).map { c.getJSONArray(it) }; else -> continue }
        for (line in lines) for (i in 0 until line.length() - 1) {
            val a = line.getJSONArray(i); val b = line.getJSONArray(i + 1)
            val ax = (a.getDouble(0) - lng) * kx; val ay = (a.getDouble(1) - lat) * ky
            val dx = (b.getDouble(0) - lng) * kx - ax; val dy = (b.getDouble(1) - lat) * ky - ay
            val l2 = dx * dx + dy * dy; if (l2 < 1e-6) continue
            val t = (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0)
            val px = ax + t * dx; val py = ay + t * dy
            val dist = Math.hypot(px, py); if (dist > SNAP_MAX_M) continue
            var cost = dist
            if (moving && heading != null) {
                val diff = abs(angleDelta(heading, Math.toDegrees(Math.atan2(dx, dy))))
                if (minOf(diff, 180 - diff) > 50) cost += 15.0          // keresztben álló út: csak ha nincs jobb
            }
            if (cost < bestCost) { bestCost = cost; best = LatLng(lat + py / ky, lng + px / kx) }
        }
    }
    return best
}

/** Útszám-táblák az autópályákon / gyorsforgalmi utakon: a legfelső rétegbe (a tervezett út vonala se takarja). */
fun addHighwayShields(style: Style, dark: Boolean) {
    if (style.getSource("openmaptiles") == null || style.getLayer("hw-ref") != null) return
    val mw = if (dark) "#F5B942" else "#E8921A"; val tr = if (dark) "#D9C08A" else "#C9A24E"
    style.addLayer(SymbolLayer("hw-ref", "openmaptiles").withSourceLayer("transportation_name")
        .withFilter(Expression.all(Expression.has("ref"), Expression.any(Expression.eq(get("class"), Expression.literal("motorway")), Expression.eq(get("class"), Expression.literal("trunk")))))
        .withProperties(symbolPlacement(Property.SYMBOL_PLACEMENT_LINE), symbolSpacing(320f), textField(get("ref")), textFont(arrayOf("Noto Sans Bold")),
            textSize(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(6f, 11.5f), Expression.stop(10f, 13.5f), Expression.stop(14f, 15f))),
            textColor("#1A1205"), textHaloColor(Expression.switchCase(Expression.eq(get("class"), Expression.literal("motorway")), Expression.literal(mw), Expression.literal(tr))),
            textHaloWidth(5f), textRotationAlignment(Property.TEXT_ROTATION_ALIGNMENT_VIEWPORT), textKeepUpright(true), textPadding(12f), textAllowOverlap(false))
        .apply { minZoom = 5f })
}

/**
 * Útszám-pontok a tervezett úton: az egymást követő, azonos útszámú manőverek egy szakasszá vonva; a szakasz közepére
 * egy tábla, 60 km-nél hosszabb szakaszon 60 km-enként még egy. Autópálya a téma színe, egyéb út annak világosabb árnyalata.
 */
private fun refMarks(r: NavRoute, from: Int, t: RoadTint): List<JSONObject> {
    val out = ArrayList<JSONObject>()
    val mw = t.motorway; val other = t.trunk
    var i = 0; val ms = r.maneuvers
    while (i < ms.size) {
        val ref = ms[i].ref; var j = i
        while (j + 1 < ms.size && ms[j + 1].ref == ref) j++
        if (ref != null) {
            val a = maxOf(ms[i].begin, from); val b = minOf(ms[j].end, r.points.size - 1)
            if (b > a) {
                val len = r.cum[b] - r.cum[a]
                val n = maxOf(1, (len / 60_000).toInt())
                for (k in 0 until n) {
                    val target = r.cum[a] + len * (k + 0.5) / n
                    var p = a; while (p < b && r.cum[p + 1] < target) p++
                    val q = r.points[p]
                    out.add(JSONObject().put("type", "Feature").put("properties", JSONObject().put("ref", ref).put("bg", if (ref.startsWith("M")) mw else other))
                        .put("geometry", pointGeom(q.lat, q.lng)))
                }
            }
        }
        i = j + 1
    }
    return out
}

// ───────── Térkép-nézet és elmosott háttér ─────────
@Composable
fun rememberMapView(): MapView {
    val ctx = LocalContext.current; val owner = LocalLifecycleOwner.current
    val view = remember {
        MapLibre.getInstance(ctx); setTileCache(ctx)
        MapView(ctx, MapLibreMapOptions.createFromAttributes(ctx).textureMode(true).logoEnabled(false).compassEnabled(false).rotateGesturesEnabled(false).tiltGesturesEnabled(false))
    }
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> when (e) {
            Lifecycle.Event.ON_START -> view.onStart(); Lifecycle.Event.ON_RESUME -> view.onResume()
            Lifecycle.Event.ON_PAUSE -> view.onPause(); Lifecycle.Event.ON_STOP -> view.onStop(); Lifecycle.Event.ON_DESTROY -> view.onDestroy(); else -> {} } }
        owner.lifecycle.addObserver(obs); view.onCreate(null)
        val st = owner.lifecycle.currentState
        if (st.isAtLeast(Lifecycle.State.STARTED)) view.onStart(); if (st.isAtLeast(Lifecycle.State.RESUMED)) view.onResume()
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    return view
}

/** A kamera mentett állapota (visszatéréskor innen folytatódik). */
private data class CamState(val lat: Double, val lng: Double, val zoom: Double, val bearing: Double)

/** A térképablakon kívül látható elmosott háttér: ugyanaz a térkép, a térképablak kameráját követi (a webes „veil” + tükör-canvas megfelelője). */
@Composable
fun BlurredBackdrop(cam: SharedCamera, dark: Boolean, window: IntArray?, modifier: Modifier = Modifier) {
    val tint = pal.primary
    val view = rememberMapView()
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    LaunchedEffect(Unit) { view.getMapAsync { m -> m.uiSettings.setAllGesturesEnabled(false); m.uiSettings.isAttributionEnabled = false; map = m } }
    val hue = pal.hue
    LaunchedEffect(map, tint, hue) { map?.style?.takeIf { it.isFullyLoaded }?.let { runCatching { applyMapContrast(it, dark, hue); applyRoadTint(it, roadTint(tint, dark, hue)) } } }
    LaunchedEffect(map, dark) { map?.setStyle(Style.Builder().fromUri(MAP_STYLE_URL)) { runCatching { addContextLayers(it, dark, hue) }; applyMapContrast(it, dark, hue); runCatching { addHighwayLayers(it, dark); addHighwayShields(it, dark); applyRoadTint(it, roadTint(tint, dark, hue)) }; runCatching { addSnapLayer(it) } } }
    LaunchedEffect(map, window) { val w = window; if (map != null && w != null) map!!.setPadding(w[0], w[1], w[2], w[3]) }
    // A kamera állapotát snapshotFlow-n át olvassuk: így a háttér nem rekomponálódik és a korutin nem indul újra minden képkockán,
    // a mozgás pedig ugyanabban a ritmusban követi a térképablakot (zoomnál nincs kései, "ugráló" háttér).
    LaunchedEffect(map) {
        val m = map ?: return@LaunchedEffect
        snapshotFlow { CamState(cam.lat, cam.lng, cam.zoom, cam.bearing) }.collect { c ->
            m.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(MLatLng(c.lat, c.lng)).zoom(c.zoom).bearing(c.bearing).build()))
        }
    }
    AndroidView({ view }, modifier)
}

// ───────── Jelölő-állapot és a térkép ─────────
/** Egy jelölő állapota. A képernyő-koordináta és a forgatás Compose-állapot, de csak a layout/rajzolási fázisban olvassuk, ezért nem rekomponál. */
internal class MState(var lat: Double, var lng: Double, var key: String, var animFrom: MLatLng? = null, var animTo: MLatLng? = null, var animStart: Long = 0, var animDur: Long = 0) {
    // Mások jelölője: az utolsó csomag (hely, sebesség, irány, érkezés) alapján előrejelzéssel mozog (DeadReckoning.kt)
    var pred = false; var settled = true
    var fixLat = Double.NaN; var fixLng = 0.0; var fixT = Long.MIN_VALUE; var fixAt = 0L
    var fixSpeed: Double? = null; var fixHeading: Double? = null
    var navLine: List<LatLng> = emptyList()
    val lateness = Lateness()
    var newFix = true; var offN = 0.0; var offE = 0.0
    /** Az utolsó (útra illesztés előtti) mért pont: ehhez képest dől el, jött-e új adat. */
    var rawLat = Double.NaN; var rawLng = Double.NaN
    var prevTgt: LatLng? = null; var moveHeading: Double? = null; var shownHeading: Double? = null
    /** Mikor jött legutóbb új pont, és mikor kezdődött a legutóbbi ébredés (hosszú csend utáni első pont; monoton óra). */
    var rxAt = 0L; var wokeAt = 0L
    /** Ahová a jelölő tart (ha épp csúszik, a csúszás vége): a kamera ide repül, nem egy közbenső pontra. */
    fun goal(): LatLng = animTo?.let { LatLng(it.latitude, it.longitude) } ?: LatLng(lat, lng)
    var sx by mutableFloatStateOf(HIDDEN)
    var sy by mutableFloatStateOf(HIDDEN)
    var rot by mutableFloatStateOf(Float.NaN)
}
internal const val HIDDEN = -10000f

/** Az élő térkép: MapLibre-nézet, jelölők Compose-rétegben, követés, nyomvonalak, útvonal, útra illesztés autóban. */
@Composable
fun LiveMap(
    people: List<MapPerson>, follow: FollowReq?, showTrails: Boolean, trailIds: List<String>, orientation: String, dark: Boolean,
    cam: SharedCamera, onCompass: (Float) -> Unit, addressAllowed: Boolean, onAllowAddress: () -> Unit,
    recs: List<Recording>, recActions: RecActions, select: SelectReq?, fit: FitReq?, modifier: Modifier = Modifier,
    centerRef: MutableState<(() -> MLatLng?)?>? = null, focus: FocusReq? = null, onUserTouch: () -> Unit = {},
    /** Pillanatkép a térképről (a homályos panel-háttérhez). */
    snapshotRef: MutableState<(((android.graphics.Bitmap) -> Unit) -> Unit)?>? = null,
    nav: NavMap = NavMap(), onPickRoute: (Int) -> Unit = {},
    /** „Találj meg!” kártya koppintása: navigáció indítása a személyhez (jármű választás → indítás a tervezőben). */
    onNavigateTo: (MapPerson) -> Unit = {},
    /** Súgó-bemutató: igaz → a saját jelölőn „hosszú nyomás” (ujjnyomás-kör), majd kinyílik a színválasztó; hamis → visszacsukódik. */
    ringDemo: Boolean = false,
    /** Műholdas kép az alaptérkép helyett (az utak, feliratok, jelölők fölötte maradnak). */
    satellite: Boolean = false,
    /** MapTiler-kulcs a műholdképhez (üres: csak az Esri tartalék). */
    mapTilerKey: String = "",
    /** Hazai légifotó (FÖMI/Lechner archív, a legélesebb, de régi) a műholdkép helyett. */
    ortho: Boolean = false,
    /** Google-műholdkép (a [satellite] mellett): ha a kulcs működik, ez látszik; ha nem, a MapTiler. */
    google: Boolean = false,
    /** Google Maps Platform kulcs (Map Tiles API). */
    googleKey: String = "",
) {
    val ctx = LocalContext.current; val palette = pal; val fonts = LocalFonts.current
    val view = rememberMapView()
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var ready by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    // Színválasztó kör: kinek a jelölőjén nyílt meg, és nyitva van-e (bezáráskor a visszaugrás végéig megmarad)
    var ringFor by remember { mutableStateOf<String?>(null) }
    var ringOpen by remember { mutableStateOf(false) }
    val hapticRing = androidx.compose.ui.platform.LocalHapticFeedback.current
    // Súgó-bemutató (hosszú nyomás a saját jelölőn): előbb egy növekvő ujjnyomás-kör, aztán kinyílik a színválasztó
    val pressAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(ringDemo) {
        val me = people.firstOrNull { it.isSelf }?.id ?: return@LaunchedEffect
        if (ringDemo) {
            pressAnim.snapTo(0f); pressAnim.animateTo(1f, androidx.compose.animation.core.tween(520))
            selected = null; ringFor = me; ringOpen = true
            pressAnim.animateTo(0f, androidx.compose.animation.core.tween(260))
        } else if (ringFor == me) ringOpen = false
    }
    val appGraph = remember { (ctx.applicationContext as OurPlaceApp).graph }
    var bubblePos by remember { mutableStateOf<IntOffset?>(null) }
    var bubbleBelow by remember { mutableStateOf(false) }
    val markers = remember { mutableStateMapOf<String, MState>() }
    val headings = remember { HashMap<String, Double>() }
    var flying by remember { mutableStateOf(false) }
    // A kamera-animáció kezdete: ha a „vége” jelzés (onCameraIdle) elmarad, a követés legfeljebb 2,6 mp után akkor is folytatódik
    var flyAt by remember { mutableLongStateOf(0L) }
    // Ujj a térképen (amíg rajta van, nem követünk; ha a felengedés elveszne, a követés ettől függetlenül visszaáll)
    var touching by remember { mutableStateOf(false) }
    var camMoving by remember { mutableStateOf(false) }
    var holdUntil by remember { mutableLongStateOf(0L) }
    val zoomKmh = remember { doubleArrayOf(0.0) }   // a követett személy simított sebessége (km/h) a dinamikus követési zoomhoz
    val onUserTouchNow by rememberUpdatedState(onUserTouch)
    val onPickRouteNow by rememberUpdatedState(onPickRoute)
    val navNow by rememberUpdatedState(nav)
    val peopleNow by rememberUpdatedState(people); val followNow by rememberUpdatedState(follow); val orientNow by rememberUpdatedState(orientation)
    // Kiket nézünk valójában: aki a képen (vagy a széle közelében) van, akit követünk, vagy akinek a buboréka nyitva.
    // Csak ők kapnak „nézem” jelzést (pontos mód náluk); a képen kívüliek takarékosak maradnak. Másodpercenként frissül.
    val selForFocus by rememberUpdatedState(selected)
    DisposableEffect(Unit) { onDispose { appGraph.peers.setFocus(null) } }
    LaunchedEffect(map) {
        val m = map ?: return@LaunchedEffect
        var last: Set<String>? = null
        while (true) {
            val b = if (appGraph.engine.isVisible) runCatching { m.projection.visibleRegion.latLngBounds }.getOrNull() else null
            if (b != null) {
                val pLat = (b.latitudeNorth - b.latitudeSouth) * .5; val pLng = (b.longitudeEast - b.longitudeWest) * .5
                val set = peopleNow.filter { p ->
                    if (p.isSelf) return@filter false
                    val l = p.points.lastOrNull() ?: return@filter false
                    p.id == followNow?.id || p.id == selForFocus ||
                        (l.lat in (b.latitudeSouth - pLat)..(b.latitudeNorth + pLat) && l.lng in (b.longitudeWest - pLng)..(b.longitudeEast + pLng))
                }.map { it.id }.toSet()
                if (set != last) { last = set; appGraph.peers.setFocus(set) }
            }
            kotlinx.coroutines.delay(1000)
        }
    }
    val selectedNow by rememberUpdatedState(selected)
    // Rögzített útvonalak: kijelölt útvonal (id + a koppintás helye), annak adatlapja és a két végpont-buborék helye
    var selRec by remember { mutableStateOf<Pair<String, MLatLng>?>(null) }
    var recBubblePos by remember { mutableStateOf<IntOffset?>(null) }
    var recBubbleBelow by remember { mutableStateOf(false) }
    val recsNow by rememberUpdatedState(recs)
    val selRecNow by rememberUpdatedState(selRec)
    val recMarks = remember { mutableStateMapOf<String, RMark>() }
    // „Találjanak el hozzám”: gyalogút az úthálózaton (csak kérésre, gombnyomásra)
    val scope = rememberCoroutineScope()
    var road by remember { mutableStateOf<RoadRoute?>(null) }
    var roadWanted by remember { mutableStateOf<String?>(null) }
    var roadBusy by remember { mutableStateOf(false) }
    var roadFailed by remember { mutableStateOf(false) }
    var roadTryAt by remember { mutableLongStateOf(0L) }
    val engine = remember { (ctx.applicationContext as OurPlaceApp).graph.engine }
    /** A jelölő iránya: a sajátnál az élő iránytű, a társaknál a kapott haladási irány. */
    fun headingOf(id: String, self: Boolean): Double? = if (self) engine.liveHeading ?: headings[id] else headings[id]

    LaunchedEffect(Unit) {
        // Követés közben az érintés azonnal leállítja a kamera-követést (különben a képkockánkénti moveCamera visszaugrasztja a térképet az ujj alól,
        // és a görgetés / nagyítás nem megy); az ujj felemelése után FOLLOW_RESUME_MS múlva folytatódik a követés. Az eseményt nem nyeljük el.
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> { touching = true; holdUntil = Long.MAX_VALUE; onUserTouchNow() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; holdUntil = System.currentTimeMillis() + FOLLOW_RESUME_MS }
            }
            false
        }
        view.getMapAsync { m ->
            // A forrásmegjelölés (i) a Beállítások → Térkép forrás alatt van; a sarokban a nagyítós (útvonaltervező) buborék ül
            m.uiSettings.apply { isRotateGesturesEnabled = false; isTiltGesturesEnabled = false; isCompassEnabled = false; isLogoEnabled = false; isAttributionEnabled = false }
            m.setMinZoomPreference(2.0)
            // Kezdő kamera: az utolsó mentett saját hely (ha van), így nem Budapestről indul; a pontos fix után a MapScreen ugrat rá
            val lk = engine.lastKnown
            val startLat = lk?.lat ?: 47.4979; val startLng = lk?.lng ?: 19.0402; val startZoom = if (lk != null) FOCUS_ZOOM else 12.0
            m.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(MLatLng(startLat, startLng)).zoom(startZoom).build()))
            cam.lat = startLat; cam.lng = startLng; cam.zoom = startZoom
            m.addOnCameraMoveStartedListener { reason ->
                camMoving = true
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) holdUntil = Long.MAX_VALUE
            }
            m.addOnCameraMoveListener {
                val c = m.cameraPosition; cam.lat = c.target!!.latitude; cam.lng = c.target!!.longitude; cam.zoom = c.zoom; cam.bearing = c.bearing; onCompass((-c.bearing).toFloat())
            }
            m.addOnCameraIdleListener { camMoving = false; flying = false; if (holdUntil == Long.MAX_VALUE) holdUntil = System.currentTimeMillis() + FOLLOW_RESUME_MS }
            // a jelölők Compose-rétegben ülnek a térkép fölött, a rájuk koppintást ők maguk kezelik
            m.addOnMapClickListener { ll ->
                selected = null
                // Az útvonal-vonalra koppintás: a vonal körüli ±24 dp-s sávban keresünk (ujjal nehéz a 5 px-es vonalat eltalálni)
                val pt = m.projection.toScreenLocation(ll); val r = 24 * ctx.resources.displayMetrics.density
                // Alternatív útvonalra koppintás: azt választja
                val alt = runCatching { m.queryRenderedFeatures(RectF(pt.x - r, pt.y - r, pt.x + r, pt.y + r), "nav-alt").firstOrNull()?.getNumberProperty("i")?.toInt() }.getOrNull()
                if (alt != null) { onPickRouteNow(alt); return@addOnMapClickListener true }
                val hit = runCatching { m.queryRenderedFeatures(RectF(pt.x - r, pt.y - r, pt.x + r, pt.y + r), "recs").firstOrNull()?.getStringProperty("id") }.getOrNull()
                selRec = if (hit != null && recsNow.any { it.id == hit }) hit to ll else null
                true
            }
            centerRef?.value = { m.cameraPosition.target }
            snapshotRef?.value = { cb -> runCatching { m.snapshot { b -> cb(b) } } }
            map = m
        }
    }
    LaunchedEffect(map, dark) {
        val m = map ?: return@LaunchedEffect
        ready = false
        m.setStyle(Style.Builder().fromUri(MAP_STYLE_URL)) { style ->
            runCatching { addContextLayers(style, dark, palette.hue) }
            applyMapContrast(style, dark, palette.hue)
            runCatching { addHighwayLayers(style, dark) }
            runCatching { addSnapLayer(style) }
            style.addSource(GeoJsonSource("trails"))
            style.addLayer(LineLayer("trails-glow", "trails").withProperties(lineColor(get("color")), lineWidth(13f), lineOpacity(0.28f), lineBlur(5f), lineCap("round"), lineJoin("round")))
            style.addLayer(LineLayer("trails", "trails").withProperties(lineColor(get("color")), lineWidth(4f), lineOpacity(0.96f), lineBlur(0.15f), lineCap("round"), lineJoin("round")))
            // Rögzített útvonalak (vastagabb, mint az élő nyomvonal) és a „Találjanak el hozzám” út (szaggatott légvonal / folytonos gyalogút)
            style.addSource(GeoJsonSource("recs"))
            style.addLayer(LineLayer("recs-glow", "recs").withProperties(lineColor(get("color")), lineWidth(15f), lineOpacity(0.25f), lineBlur(5f), lineCap("round"), lineJoin("round")))
            style.addLayer(LineLayer("recs", "recs").withProperties(lineColor(get("color")), lineWidth(5.5f), lineOpacity(0.98f), lineCap("round"), lineJoin("round")))
            style.addSource(GeoJsonSource("route"))
            style.addLayer(LineLayer("route-glow", "route").withProperties(lineColor(get("color")), lineWidth(13f), lineOpacity(0.3f), lineBlur(5f), lineCap("round"), lineJoin("round")))
            style.addLayer(LineLayer("route-air", "route").withFilter(Expression.eq(get("road"), Expression.literal(false)))
                .withProperties(lineColor(get("color")), lineWidth(4f), lineDasharray(arrayOf(1.5f, 1.8f)), lineCap("butt")))
            style.addLayer(LineLayer("route-road", "route").withFilter(Expression.eq(get("road"), Expression.literal(true)))
                .withProperties(lineColor(get("color")), lineWidth(5f), lineCap("round"), lineJoin("round")))
            // Navigáció: társak útvonala (szaggatott, a színükkel) és úticélja, a tervező változatai, a kiválasztott / aktív útvonal, megállók
            style.addSource(GeoJsonSource("nav-peer"))
            style.addLayer(LineLayer("nav-peer", "nav-peer").withFilter(Expression.eq(Expression.geometryType(), Expression.literal("LineString")))
                .withProperties(lineColor(get("color")), lineWidth(4f), lineOpacity(0.8f), lineDasharray(arrayOf(1.2f, 1.2f)), lineCap("round"), lineJoin("round")))
            style.addLayer(CircleLayer("nav-peer-dest", "nav-peer").withFilter(Expression.eq(Expression.geometryType(), Expression.literal("Point")))
                .withProperties(circleRadius(7f), circleColor(get("color")), circleStrokeColor("#FFFFFF"), circleStrokeWidth(2.5f)))
            style.addSource(GeoJsonSource("nav-alt"))
            style.addLayer(LineLayer("nav-alt-casing", "nav-alt").withProperties(lineColor("#0B0F14"), lineWidth(11f), lineOpacity(0.45f), lineCap("round"), lineJoin("round")))
            style.addLayer(LineLayer("nav-alt", "nav-alt").withProperties(lineColor("#8A93A0"), lineWidth(6f), lineOpacity(0.85f), lineCap("round"), lineJoin("round")))
            style.addSource(GeoJsonSource("nav"))
            style.addLayer(LineLayer("nav-casing", "nav").withProperties(lineColor("#0B0F14"), lineWidth(12f), lineOpacity(0.55f), lineCap("round"), lineJoin("round")))
            // Az útvonal a téma kiegészítő színében (lilához zöld, kékhez sárga, sárgához kék, zöldhöz bíbor, korallhoz türkiz)
            style.addLayer(LineLayer("nav-glow", "nav").withProperties(lineColor(hex(palette.route)), lineWidth(16f), lineOpacity(0.28f), lineBlur(6f), lineCap("round"), lineJoin("round")))
            style.addLayer(LineLayer("nav", "nav").withProperties(lineColor(hex(palette.route)), lineWidth(8f), lineCap("round"), lineJoin("round")))
            // Betanítás: a megtett út teljesen eltérő (sárga) színnel, az útvonal fölött
            // Forgalom az útvonalon: narancs (lassú) és fölötte piros (álló sor) – az útvonal fölött, a címkék alatt
            style.addSource(GeoJsonSource("nav-jam"))
            style.addLayer(LineLayer("nav-jam-1", "nav-jam").withFilter(Expression.eq(get("lv"), Expression.literal(1)))
                .withProperties(lineColor(JAM_SLOW_HEX), lineWidth(8f), lineCap("butt"), lineJoin("round")))
            style.addLayer(LineLayer("nav-jam-2", "nav-jam").withFilter(Expression.eq(get("lv"), Expression.literal(2)))
                .withProperties(lineColor(JAM_STOP_HEX), lineWidth(8f), lineCap("butt"), lineJoin("round")))
            style.addSource(GeoJsonSource("nav-train"))
            style.addLayer(LineLayer("nav-train-casing", "nav-train").withProperties(lineColor("#0B0F14"), lineWidth(12f), lineOpacity(0.6f), lineCap("round"), lineJoin("round")))
            style.addLayer(LineLayer("nav-train", "nav-train").withProperties(lineColor(TRAIN_HEX), lineWidth(7f), lineCap("round"), lineJoin("round")))
            // Útszámok (M5, 7…) táblaszerűen a vonal mentén, közelítve az utcanevek is végig
            style.addSource(GeoJsonSource("nav-labels"))
            style.addLayer(SymbolLayer("nav-names", "nav-labels").withFilter(Expression.has("name")).withProperties(
                symbolPlacement(Property.SYMBOL_PLACEMENT_LINE), symbolSpacing(260f), textField(get("name")), textFont(arrayOf("Noto Sans Regular")),
                textSize(12.5f), textColor("#FFFFFF"), textHaloColor("#0B0F14"), textHaloWidth(2f), textMaxAngle(35f), textPadding(4f), textOffset(arrayOf(0f, -0.9f)))
                .apply { minZoom = 14f })
            // Útszám-táblák a tervezett úton: szakaszonként (azonos útszámú manőverek összevonva) a közepén, hosszú szakaszon
            // 60 km-enként ismételve – minden nagyításon mind látszik (M7, M0, M5 egyszerre), a vonal fölött
            runCatching { addHighwayShields(style, dark) }
            style.addSource(GeoJsonSource("nav-refs"))
            style.addLayer(SymbolLayer("nav-ref", "nav-refs").withProperties(
                textField(get("ref")), textFont(arrayOf("Noto Sans Bold")), textSize(15f), textColor("#1A1205"), textHaloColor(get("bg")), textHaloWidth(5f), textHaloBlur(0f),
                textAllowOverlap(true), textIgnorePlacement(false), textPadding(2f)))
            style.addSource(GeoJsonSource("nav-stops"))
            style.addLayer(CircleLayer("nav-stops", "nav-stops").withProperties(
                circleRadius(Expression.switchCase(get("last"), Expression.literal(9f), Expression.literal(6.5f))),
                circleColor(Expression.switchCase(get("last"), Expression.literal(hex(palette.route)), Expression.literal("#FFFFFF"))),
                circleStrokeColor(Expression.switchCase(get("last"), Expression.literal("#FFFFFF"), Expression.literal(hex(palette.route)))), circleStrokeWidth(3f)))
            // Fix sebességmérők az útvonalon: bekarikázott kamera-piktogram, minden fölött
            // A körös alap (fehér korong, piros gyűrű) képfájl nélkül is kirajzolódik; erre kerül a fényképezőgép-ikon
            style.addSource(GeoJsonSource("nav-cams"))
            style.addLayer(CircleLayer("nav-cams-ring", "nav-cams").withProperties(circleRadius(14f), circleColor("#FFFFFF"), circleStrokeColor("#E5243B"), circleStrokeWidth(3f)))
            runCatching {
                style.addImage("cam-icon", cameraIcon(ctx.resources.displayMetrics.density))
                style.addLayer(SymbolLayer("nav-cams", "nav-cams").withProperties(iconImage("cam-icon"), iconAllowOverlap(true), iconIgnorePlacement(true), iconSize(1f)))
            }
            runCatching { applyRoadTint(style, roadTint(palette.primary, dark, palette.hue)) }
            ready = true
        }
    }

    // Jelölők és nyomvonalak
    LaunchedEffect(people, ready, showTrails, trailIds, dark) {
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        val style = m.style ?: return@LaunchedEffect
        val alive = people.map { it.id }.toSet()
        markers.keys.retainAll(alive); headings.keys.retainAll(alive)
        for (p in people) {
            val last = p.points.lastOrNull() ?: continue
            val key = "${p.avatar?.hashCode() ?: 0}|${p.name}|${p.color}|$dark"
            (p.heading ?: headingFromTrack(p.points))?.let { headings[p.id] = it }
            val s = markers[p.id]
            if (s == null) markers[p.id] = MState(last.lat, last.lng, key)
            else {
                s.key = key
                if (!(abs(s.rawLat - last.lat) <= 1e-9 && abs(s.rawLng - last.lng) <= 1e-9)) {
                    s.rawLat = last.lat; s.rawLng = last.lng
                    val prev = p.points.getOrNull(p.points.size - 2)
                    // Autóban a saját jelölő az útra kerül
                    val sn = if (p.isSelf && p.car) snapToRoad(m, last.lat, last.lng, headings[p.id], (p.speed ?: 0.0) >= 2.0) else null
                    s.animFrom = MLatLng(s.lat, s.lng); s.animTo = MLatLng(sn?.lat ?: last.lat, sn?.lng ?: last.lng); s.animStart = System.nanoTime() / 1_000_000
                    s.animDur = animationDurationMs(prev?.t, last.t)
                    // Hosszú csend után az első 15 mp az ébredés (nyitás): a jelölő nem csúszik át a városon, hanem az új helyére kerül
                    if (s.animStart - s.rxAt > 10_000) s.wokeAt = s.animStart
                    s.rxAt = s.animStart
                    val to = s.goal()
                    if (p.isSelf && markerJumps(distanceMeters(LatLng(s.lat, s.lng), to), prev?.t, last.t, s.animStart - s.wokeAt < 15_000)) { s.lat = to.lat; s.lng = to.lng; s.animTo = null; s.animFrom = null }
                }
            }
            // Mások: nem a régi „odaanimálás”, hanem előrejelzés az utolsó csomagból; új csomagnál csak a cél korrigálódik, a jelölő simul hozzá
            if (!p.isSelf) markers[p.id]?.let { st ->
                st.pred = true
                val speed = if (p.stoppedSince != null) null else p.speed
                if (st.fixT != last.t) {
                    val rx = System.nanoTime() / 1_000_000
                    // Autóban ülő társ: a pont az útra kerül (nem a házak között / az út mellett jelenik meg)
                    val sn = if (p.car) snapToRoad(m, last.lat, last.lng, headings[p.id], (p.speed ?: 0.0) >= 2.0) else null
                    st.fixLat = sn?.lat ?: last.lat; st.fixLng = sn?.lng ?: last.lng; st.fixT = last.t
                    st.fixAt = rx - (p.measuredAt?.let { st.lateness.of(rx, it) } ?: 0L)
                    st.newFix = true; st.moveHeading = null; st.prevTgt = null
                }
                if (st.fixSpeed != speed || st.fixHeading != headings[p.id] || st.navLine != p.navLine) st.newFix = true
                st.fixSpeed = speed
                st.fixHeading = headings[p.id]
                st.navLine = p.navLine
                st.animTo = null; st.animFrom = null
            }
        }
        val trailFeatures = if (showTrails || trailIds.isNotEmpty()) people.filter { (showTrails || it.id in trailIds) && it.points.size > 1 }.map { p ->
            JSONObject().put("type", "Feature").put("properties", JSONObject().put("color", p.color))
                .put("geometry", JSONObject().put("type", "MultiLineString").put("coordinates", JSONArray(trailSegments(p.points).map { seg -> JSONArray(seg.map { JSONArray(listOf(it.lng, it.lat)) }) }))) } else emptyList()
        (style.getSource("trails") as? GeoJsonSource)?.setGeoJson(JSONObject().put("type", "FeatureCollection").put("features", JSONArray(trailFeatures)).toString())
    }

    // Rögzített útvonalak vonala
    LaunchedEffect(recs, ready) {
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        val style = m.style ?: return@LaunchedEffect
        recMarks.keys.retainAll(recs.map { it.id }.toSet())
        val feats = recs.filter { it.points.size > 1 }.map { r ->
            val pts = if (r.points.size > 800) simplifyTrack(r.points, 800, 1.0) else r.points
            JSONObject().put("type", "Feature").put("properties", JSONObject().put("id", r.id).put("color", r.color))
                .put("geometry", JSONObject().put("type", "LineString").put("coordinates", JSONArray(pts.map { JSONArray(listOf(it.lng, it.lat)) })))
        }
        (style.getSource("recs") as? GeoJsonSource)?.setGeoJson(JSONObject().put("type", "FeatureCollection").put("features", JSONArray(feats)).toString())
    }
    LaunchedEffect(recs) { val s = selRec; if (s != null && recs.none { it.id == s.first }) selRec = null }

    // „Találjanak el hozzám”: ha a kijelölt személy bekapcsolta, a saját helyzetemtől hozzá vezető utat rajzoljuk az ő színével
    val tgt = people.firstOrNull { it.id == selected }?.takeIf { it.meeting && !it.isSelf }
    val meP = people.firstOrNull { it.isSelf }?.points?.lastOrNull(); val tgP = tgt?.points?.lastOrNull()
    val route: RouteInfo? = if (tgt != null && meP != null && tgP != null) {
        val a = LatLng(meP.lat, meP.lng); val b = LatLng(tgP.lat, tgP.lng)
        val rr = road?.takeIf { it.forId == tgt.id && roadWanted == tgt.id }
        if (rr != null) RouteInfo(tgt.id, listOf(a) + rr.coords + listOf(b), rr.meters, true) else airRoute(tgt.id, a, b)
    } else null
    val routeColor = tgt?.color
    LaunchedEffect(route, routeColor, ready) {
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        val style = m.style ?: return@LaunchedEffect
        val feats = if (route != null && routeColor != null) listOf(JSONObject().put("type", "Feature").put("properties", JSONObject().put("color", routeColor).put("road", route.road))
            .put("geometry", JSONObject().put("type", "LineString").put("coordinates", JSONArray(route.coords.map { JSONArray(listOf(it.lng, it.lat)) })))) else emptyList()
        (style.getSource("route") as? GeoJsonSource)?.setGeoJson(JSONObject().put("type", "FeatureCollection").put("features", JSONArray(feats)).toString())
    }
    LaunchedEffect(selected) { if (selected != roadWanted) { roadWanted = null; road = null; roadFailed = false } }
    LaunchedEffect(roadWanted, meP?.lat, meP?.lng, tgP?.lat, tgP?.lng) {
        val w = roadWanted ?: return@LaunchedEffect
        val a = meP ?: return@LaunchedEffect; val b = tgP ?: return@LaunchedEffect
        if (w != tgt?.id || roadBusy) return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (now - roadTryAt < 20_000) return@LaunchedEffect          // hibánál / gyors mozgásnál sem kérdezzük 20 mp-nél gyakrabban
        val from = LatLng(a.lat, a.lng); val to = LatLng(b.lat, b.lng)
        val cur = road?.takeIf { it.forId == w }
        if (!shouldRefetchRoute(cur?.from, cur?.to, from, to, cur?.at ?: 0L, now)) return@LaunchedEffect
        roadBusy = true; roadTryAt = now
        scope.launch {
            runCatching { lookupFootRoute(from, to) }
                .onSuccess { road = RoadRoute(w, from, to, it.coords, it.meters, System.currentTimeMillis()); roadFailed = false }
                .onFailure { roadFailed = true }
            roadBusy = false
        }
    }
    // ── Navigáció rajzolása ──
    val primaryHex = hex(palette.primary)
    // Színtéma-váltás: a világos térkép tónusa és az utak a stílus újratöltése nélkül kapják az új árnyalatokat
    LaunchedEffect(ortho, satellite, ready) { if (ready) map?.style?.let { runCatching { applyOrtho(it, ortho); dimRoads(it, satellite || ortho) } } }
    // Google-kép: munkamenet (tízpercenként egy próbacsempével ellenőrizve, hogy ad-e még képet); ha nem megy, a MapTiler veszi át
    val gKey = googleKey.trim()
    var gFailed by remember(google, gKey) { mutableStateOf(false) }
    LaunchedEffect(google, ready, gKey) {
        if (!ready) return@LaunchedEffect
        if (!google || gKey.isEmpty()) { map?.style?.let { runCatching { applyGoogle(it, gKey, null); dimRoads(it, satellite || ortho) } }; return@LaunchedEffect }
        var lastProbe = 0L; var lastView = ""; var applied: String? = "-"
        while (true) {
            val m = map
            var s = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { googleSession(ctx, gKey) }
            val cam = m?.cameraPosition; val t = cam?.target
            if (s != null && cam != null && t != null && System.currentTimeMillis() - lastProbe > 10 * 60_000L) {
                lastProbe = System.currentTimeMillis()
                val z = cam.zoom.toInt().coerceIn(3, 18)
                if (kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { googleTileOk(gKey, s!!, t.latitude, t.longitude, z) } == false) s = null
            }
            gFailed = s == null
            // Csak változáskor (új munkamenet, kiesés, vagy stílus-újratöltés után hiányzó forrás)
            m?.style?.let { st -> if (s != applied || (s != null && st.getSource(G_SOURCE) == null)) runCatching {
                val was = googleActive.value; applyGoogle(st, gKey, s); applied = s
                if (was && s == null) dimRoads(st, satellite || ortho)
            } }
            // A forrásmegjelölés a látott területre (csak ha a nézet érdemben változott)
            if (s != null && m != null && cam != null) {
                val b = m.projection.visibleRegion.latLngBounds; val z = cam.zoom.toInt().coerceIn(0, 22)
                val view = "$z/${googleTileZoom(cam.zoom)}/${"%.3f".format(b.latitudeNorth)}/${"%.3f".format(b.longitudeWest)}"
                if (view != lastView) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { googleViewport(gKey, s!!, z, b.latitudeNorth, b.latitudeSouth, b.longitudeEast, b.longitudeWest) }
                        ?.let { v ->
                            lastView = view
                            v.copyright?.let { googleAttribution.value = "Google · $it" }
                            // Ha más a legnagyobb elérhető szint, a forrás újraépül (a következő körben az applyGoogle teszi vissza)
                            v.maxZoom?.let { mz -> m.style?.let { st -> runCatching { setGoogleMaxZoom(st, mz, m.cameraPosition.zoom); if (st.getSource(G_SOURCE) == null) { applyGoogle(st, gKey, s); applied = s } } } }
                        }
                }
            }
            kotlinx.coroutines.delay(if (s == null) 60_000L else 3000L)
        }
    }
    // A MapTiler / Esri műholdkép csak akkor, ha nem a Google-kép látszik
    val satOn = satellite && !(google && gKey.isNotEmpty() && !gFailed)
    val mtKey = mapTilerKey.trim()
    // Több jelölt kulcs is megadható vesszővel (pl. ha egy betű kétértelmű: kis l / nagy I) – az első működő számít
    val mtKeys = remember(mtKey) { mtKey.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
    LaunchedEffect(satOn, ready, mtKey) {
        if (!ready) return@LaunchedEffect
        // Előbb a forrás (hogy ne töltsön feleslegesen az Esriből, ha a MapTiler megy), utána a réteg
        if (satOn) {
            val good = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { mtKeys.firstOrNull { mapTilerUsable(it) } }
            map?.style?.let { st -> runCatching { setSatelliteProvider(st, good ?: "") } }
        }
        map?.style?.let { runCatching { applySatellite(it, satOn) } }
        // Bekapcsolt műholdas módban: forrásválasztás (MapTiler, ha a kulcs működik; különben Esri), és Esrinél közelről
        // megnézzük, van-e a területen élesebb kép, és ahhoz igazítjuk a forrást
        while (satOn) {
            val m = map
            val good = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { mtKeys.firstOrNull { mapTilerUsable(it) } }
            val usable = good != null
            m?.style?.let { st -> runCatching { setSatelliteProvider(st, good ?: "") } }
            val cam = m?.cameraPosition
            if (m != null && !usable && cam?.target != null && cam.zoom >= 16.5) {
                val t = cam.target!!
                val best = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { satProbe(t.latitude, t.longitude) }
                m.style?.let { st -> runCatching { setSatelliteMaxZoom(st, best) } }
            }
            kotlinx.coroutines.delay(2000)
        }
    }
    LaunchedEffect(primaryHex, palette.hue, ready) { if (ready) map?.style?.let { runCatching { applyMapContrast(it, dark, palette.hue); applyRoadTint(it, roadTint(palette.primary, dark, palette.hue)); dimRoads(it, satellite || ortho) } } }
    val routeHex = hex(palette.route)       // az útvonal a téma kiegészítő színében (erős kontraszt)
    LaunchedEffect(nav.routes, nav.selected, nav.active, nav.activeFrom, nav.stops, nav.peers, ready, routeHex) {
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        val style = m.style ?: return@LaunchedEffect
        // a színtéma változhat a stílus újraépítése nélkül
        (style.getLayer("nav") as? LineLayer)?.setProperties(lineColor(routeHex)); (style.getLayer("nav-glow") as? LineLayer)?.setProperties(lineColor(routeHex))
        (style.getLayer("nav-stops") as? CircleLayer)?.setProperties(
            circleColor(Expression.switchCase(get("last"), Expression.literal(routeHex), Expression.literal("#FFFFFF"))),
            circleStrokeColor(Expression.switchCase(get("last"), Expression.literal("#FFFFFF"), Expression.literal(routeHex))))
        val main = nav.active?.points?.drop(nav.activeFrom.coerceAtLeast(0))?.takeIf { it.size >= 2 } ?: nav.routes.getOrNull(nav.selected)?.points
        (style.getSource("nav") as? GeoJsonSource)?.setGeoJson(fc(listOfNotNull(main?.let { JSONObject().put("type", "Feature").put("properties", JSONObject()).put("geometry", line(it)) })))
        val alts = if (nav.active != null) emptyList() else nav.routes.mapIndexedNotNull { i, r -> if (i == nav.selected) null else
            JSONObject().put("type", "Feature").put("properties", JSONObject().put("i", i)).put("geometry", line(r.points)) }
        (style.getSource("nav-alt") as? GeoJsonSource)?.setGeoJson(fc(alts))
        // Útszám- és utcanév-címkék: manőverenként a vonal adott szakaszán (aktív navigációnál a még hátralévő részen)
        val lr = nav.active ?: nav.routes.getOrNull(nav.selected)
        val labels = lr?.maneuvers?.mapNotNull { m ->
            val from = maxOf(m.begin, if (nav.active != null) nav.activeFrom else 0); val to = minOf(m.end, lr.points.size - 1)
            if (to - from < 1 || (m.ref == null && m.streetName == null)) null
            else JSONObject().put("type", "Feature").put("properties", JSONObject().apply { m.ref?.let { put("ref", it) }; m.streetName?.let { put("name", it) } })
                .put("geometry", line(lr.points.subList(from, to + 1)))
        } ?: emptyList()
        (style.getSource("nav-labels") as? GeoJsonSource)?.setGeoJson(fc(labels))
        (style.getSource("nav-refs") as? GeoJsonSource)?.setGeoJson(fc(if (lr == null) emptyList() else refMarks(lr, if (nav.active != null) nav.activeFrom else 0, roadTint(palette.primary, dark, palette.hue))))
        (style.getSource("nav-stops") as? GeoJsonSource)?.setGeoJson(fc(nav.stops.mapIndexed { i, w ->
            JSONObject().put("type", "Feature").put("properties", JSONObject().put("last", i == nav.stops.lastIndex)).put("geometry", pointGeom(w.lat, w.lng)) }))
        (style.getSource("nav-peer") as? GeoJsonSource)?.setGeoJson(fc(nav.peers.flatMap { (c, n) -> listOf(
            JSONObject().put("type", "Feature").put("properties", JSONObject().put("color", c)).put("geometry", line(n.line)),
            JSONObject().put("type", "Feature").put("properties", JSONObject().put("color", c)).put("geometry", pointGeom(n.lat, n.lng))) }))
    }
    // Forgalmi szakaszok: aktív navigációnál csak a még előttünk lévők (új adatnál / haladáskor frissül)
    LaunchedEffect(nav.jams, nav.active, nav.routes, nav.selected, nav.activeFrom, ready) {
        if (!ready) return@LaunchedEffect
        val style = map?.style ?: return@LaunchedEffect
        val r = nav.active ?: nav.routes.getOrNull(nav.selected)
        val from = nav.active?.let { a -> a.cum[nav.activeFrom.coerceIn(0, a.points.size - 1)] } ?: 0.0
        val feats = if (r == null) emptyList() else jamSpans(nav.jams, from).mapNotNull { s ->
            val pts = routeSlice(r, s.from, minOf(s.to, r.lengthM)); if (pts.size < 2) null
            else JSONObject().put("type", "Feature").put("properties", JSONObject().put("lv", s.level)).put("geometry", line(pts)) }
        (style.getSource("nav-jam") as? GeoJsonSource)?.setGeoJson(fc(feats))
    }
    // Mérők: aktív navigációnál csak a még előttünk lévők
    LaunchedEffect(nav.cams, nav.active, nav.activeFrom, ready) {
        if (!ready) return@LaunchedEffect
        val style = map?.style ?: return@LaunchedEffect
        val a = nav.active
        val from = if (a != null) a.cum[nav.activeFrom.coerceIn(0, a.points.size - 1)] - 30.0 else Double.NEGATIVE_INFINITY
        (style.getSource("nav-cams") as? GeoJsonSource)?.setGeoJson(fc(nav.cams.filter { it.along >= from }.map {
            JSONObject().put("type", "Feature").put("properties", JSONObject()).put("geometry", pointGeom(it.at.lat, it.at.lng)) }))
    }
    LaunchedEffect(nav.train, ready) {
        if (!ready) return@LaunchedEffect
        val style = map?.style ?: return@LaunchedEffect
        (style.getSource("nav-train") as? GeoJsonSource)?.setGeoJson(fc(if (nav.train.size < 2) emptyList()
            else listOf(JSONObject().put("type", "Feature").put("properties", JSONObject()).put("geometry", line(nav.train)))))
    }
    // A kamera a tervezett / aktív útvonalat mutatja (a tervező lap által takart alsó részt kihagyva)
    LaunchedEffect(nav.fitN) {
        if (nav.fitN == 0) return@LaunchedEffect
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        val pts = (nav.active?.points ?: nav.routes.getOrNull(nav.selected)?.points ?: return@LaunchedEffect)
        val d = ctx.resources.displayMetrics.density
        val b = org.maplibre.android.geometry.LatLngBounds.Builder().also { bb -> pts.forEach { bb.include(MLatLng(it.lat, it.lng)) }; nav.stops.forEach { bb.include(MLatLng(it.lat, it.lng)) } }
        val h = view.height.coerceAtLeast(1)
        flying = true; flyAt = System.currentTimeMillis()
        runCatching { m.animateCamera(CameraUpdateFactory.newLatLngBounds(b.build(), (36 * d).toInt(), (70 * d).toInt(), (36 * d).toInt(), (h * nav.bottomFrac + 36 * d).toInt().coerceAtMost((h * 0.8).toInt())), 900) }
            .onFailure { flying = false }
    }
    // Kívülről kért kijelölés („Út hozzá” a kapszula menüjéből): a buborék megnyílik, a kamera a két embert együtt mutatja
    LaunchedEffect(select?.n) {
        val s = select ?: return@LaunchedEffect
        selected = s.id; selRec = null
        val m = map ?: return@LaunchedEffect
        val me = peopleNow.firstOrNull { it.isSelf }?.points?.lastOrNull(); val tg = peopleNow.firstOrNull { it.id == s.id }?.points?.lastOrNull()
        if (!ready || me == null || tg == null || s.id == SELF) return@LaunchedEffect
        flying = true; flyAt = System.currentTimeMillis()
        if (distanceMeters(LatLng(me.lat, me.lng), LatLng(tg.lat, tg.lng)) < 30) m.animateCamera(CameraUpdateFactory.newLatLngZoom(MLatLng(tg.lat, tg.lng), 17.0), 900)
        else m.animateCamera(CameraUpdateFactory.newLatLngBounds(org.maplibre.android.geometry.LatLngBounds.Builder().include(MLatLng(me.lat, me.lng)).include(MLatLng(tg.lat, tg.lng)).build(), (90 * ctx.resources.displayMetrics.density).toInt()), 1000)
    }
    // Útvonal megmutatása (mentett listából, vagy leállítás után): a kamera az egész vonalat mutatja, az adatlap a végén nyílik
    LaunchedEffect(fit?.n) {
        val f = fit ?: return@LaunchedEffect
        // a „megmutatás” és a kamera-kérés egyszerre érkezik: megvárjuk, amíg az útvonal bekerül a térkép listájába
        val r = kotlinx.coroutines.withTimeoutOrNull(2000) { snapshotFlow { recsNow.firstOrNull { it.id == f.id } }.filterNotNull().first() } ?: return@LaunchedEffect
        val last = r.points.lastOrNull() ?: return@LaunchedEffect
        selected = null; selRec = r.id to MLatLng(last.lat, last.lng)
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        flying = true; flyAt = System.currentTimeMillis()
        val pts = if (r.points.size > 300) simplifyTrack(r.points, 300, 3.0) else r.points
        val span = pts.maxOf { it.lat } - pts.minOf { it.lat } + pts.maxOf { it.lng } - pts.minOf { it.lng }
        if (pts.size < 2 || span < 0.0003) m.animateCamera(CameraUpdateFactory.newLatLngZoom(MLatLng(last.lat, last.lng), 17.0), 900)
        else m.animateCamera(CameraUpdateFactory.newLatLngBounds(org.maplibre.android.geometry.LatLngBounds.Builder().also { b -> pts.forEach { b.include(MLatLng(it.lat, it.lng)) } }.build(), (80 * ctx.resources.displayMetrics.density).toInt()), 1000)
    }

    // Animáció- és követési ciklus (a webes step())
    LaunchedEffect(map, ready) {
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        var lastStep = 0L; var lastFrame = 0L
        // Kamera-mozgás jelzése a motornak (a műholdkép ne lépkedjen egész képpontokra): minden saját léptetés előtt újra (egy érintés
        // vége törli), és csak fél másodperc mozdulatlanság után vesszük vissza, hogy lassú mozgásnál se váltogasson
        var movedAt = 0L
        /** Egy követő kameralépés, a mozgás jelzésével. */
        fun step(nowMs: Long, pos: CameraPosition) { movedAt = nowMs; m.setCameraMoving(true); m.moveCamera(CameraUpdateFactory.newCameraPosition(pos)) }
        try { while (true) withFrameMillis { nowMs ->
            val style = m.style ?: return@withFrameMillis
            if (movedAt != 0L && nowMs - movedAt > 500 && !touching) { movedAt = 0L; m.setCameraMoving(false) }
            var animating = false
            for (s in markers.values) if (s.animTo != null || (s.pred && !s.settled)) { animating = true; break }
            val idle = !animating && !camMoving && followNow == null && !flying && !(orientNow == "north" && abs(m.cameraPosition.bearing) > 0.05)
            if (idle && selectedNow == null && selRecNow == null && nowMs - lastStep < 66) return@withFrameMillis
            lastStep = nowMs
            val dt = if (lastFrame == 0L) 16.0 else (nowMs - lastFrame).coerceIn(1L, 100L).toDouble(); lastFrame = nowMs
            val tNow = System.nanoTime() / 1_000_000
            for (s in markers.values) {
                if (s.pred && !s.fixLat.isNaN()) {
                    val ageMs = tNow - s.fixAt
                    val tgt = predictPosition(LatLng(s.fixLat, s.fixLng), s.fixSpeed, s.fixHeading, ageMs, s.navLine)
                    val kLng = 111_320.0 * Math.cos(Math.toRadians(tgt.lat))
                    if (s.newFix) {                 // új adat: a jelölő marad, ahol van, a különbség fokozatosan fogy el
                        s.newFix = false
                        s.offN = (s.lat - tgt.lat) * 111_320.0; s.offE = (s.lng - tgt.lng) * kLng
                        if (kotlin.math.hypot(s.offN, s.offE) > PREDICT_SNAP_M) { s.offN = 0.0; s.offE = 0.0 }
                    } else fadeOffset(s.offN, s.offE, s.moveHeading ?: s.fixHeading, s.fixSpeed, dt).let { (n, e) -> s.offN = n; s.offE = e }
                    s.lat = tgt.lat + s.offN / 111_320.0; s.lng = tgt.lng + s.offE / kLng
                    val active = (s.fixSpeed ?: 0.0) >= PREDICT_MIN_SPEED_MS && s.fixHeading != null && ageMs < PREDICT_MAX_AGE_MS
                    // Útvonalon a nyíl a kanyarral együtt fordul: az irány a jósolt pont haladásából jön
                    val prev = s.prevTgt
                    if (prev == null) s.prevTgt = tgt
                    else if (distanceMeters(prev, tgt) >= 1.5) {
                        s.moveHeading = Math.toDegrees(Math.atan2((tgt.lng - prev.lng) * kLng, (tgt.lat - prev.lat) * 111_320.0))
                        s.prevTgt = tgt
                    }
                    s.settled = !active && kotlin.math.hypot(s.offN, s.offE) < 0.3
                    continue
                }
                val to = s.animTo ?: continue; val from = s.animFrom ?: continue
                val k = ((tNow - s.animStart).toDouble() / s.animDur).coerceIn(0.0, 1.0)
                val pos = lerpPoint(LatLng(from.latitude, from.longitude), LatLng(to.latitude, to.longitude), k)
                s.lat = pos.lat; s.lng = pos.lng
                if (k >= 1.0) { s.animTo = null; s.animFrom = null }
            }
            val bearing = m.cameraPosition.bearing
            // Jelölők: ugyanabban a képkockában vetítjük a képernyőre, mint ahogy a kamera áll, így nem késnek és nem vibrálnak
            for (p in peopleNow) {
                val s = markers[p.id] ?: continue
                val pt = m.projection.toScreenLocation(MLatLng(s.lat, s.lng))
                s.sx = pt.x; s.sy = pt.y
                val h = headingOf(p.id, p.isSelf)
                // Mások nyila nem ugrik az új irányra, hanem átfordul
                val shownH = if (s.pred && h != null) {
                    val want = s.moveHeading ?: h
                    smoothAngle(s.shownHeading ?: want, want, 1 - Math.exp(-dt / 300.0)).also { s.shownHeading = it }
                } else h
                s.rot = if (orientNow == "heading" && shownH != null) (shownH - bearing).toFloat() else Float.NaN
            }
            // Rögzített útvonalak végpont-buborékai
            for (r in recsNow) {
                val f0 = r.points.firstOrNull() ?: continue; val l0 = r.points.last()
                val mk = recMarks.getOrPut(r.id) { RMark() }
                val a = m.projection.toScreenLocation(MLatLng(f0.lat, f0.lng)); mk.sx = a.x; mk.sy = a.y
                val b = m.projection.toScreenLocation(MLatLng(l0.lat, l0.lng)); mk.ex = b.x; mk.ey = b.y
            }
            // Buborék helye
            val sel = selectedNow?.let { markers[it] }
            if (sel != null) {
                val pt = m.projection.toScreenLocation(MLatLng(sel.lat, sel.lng)); bubblePos = IntOffset(pt.x.roundToInt(), pt.y.roundToInt()); bubbleBelow = pt.y < 110 * ctx.resources.displayMetrics.density
            } else bubblePos = null
            val sr = selRecNow
            if (sr != null) {
                val pt = m.projection.toScreenLocation(sr.second); recBubblePos = IntOffset(pt.x.roundToInt(), pt.y.roundToInt()); recBubbleBelow = pt.y < 250 * ctx.resources.displayMetrics.density
            } else recBubblePos = null
            if (flying && System.currentTimeMillis() - flyAt < 2600) return@withFrameMillis
            flying = false
            // Beragadt „tartás” (pl. elveszett felengedés vagy elmaradt idle-jelzés): ujj nélkül legfeljebb FOLLOW_RESUME_MS után tovább követünk
            if (holdUntil == Long.MAX_VALUE && !touching) holdUntil = System.currentTimeMillis() + FOLLOW_RESUME_MS
            val f = followNow; val o = orientNow
            if (f != null) {
                val s = markers[f.id] ?: return@withFrameMillis
                // Simított sebesség: gyorsulásnál gyorsan (3 mp), lassulásnál / megállásnál lassan (20 mp) követi a valóságot, így a piros lámpánál nem ugrik közelre a kamera
                val ps = peopleNow.firstOrNull { it.id == f.id }
                val kmhNow = if (ps?.stoppedSince != null) 0.0 else ((ps?.speed ?: 0.0) * 3.6).coerceAtLeast(0.0)
                zoomKmh[0] += (kmhNow - zoomKmh[0]) * (1 - Math.exp(-dt / (if (kmhNow > zoomKmh[0]) ZOOM_SPEED_UP_MS else ZOOM_SPEED_DOWN_MS)))
                val selfF = peopleNow.any { it.id == f.id && it.isSelf }
                // Navigáció (saját jelölő követése): az irány az útvonalé, a jelölő a térképablak közepe alatt (előre több látszik), és kicsit távolabbi zoom
                val navCam = selfF && navNow.active != null
                val target = if (o == "heading") ((if (navCam) navNow.bearing else null) ?: headingOf(f.id, selfF) ?: bearing) else 0.0
                val padTop = if (navCam) view.height * (if (o == "heading") 0.34 else 0.14) else 0.0
                // Manőver körül a zoom lineárisan közeledik a csúcshoz (a manőver pontjánál MANEUVER_ZOOM), utána ugyanígy áll vissza:
                // járműtől függetlenül legalább gyalogos-szintű nagyítás a csúcson
                val manW = if (navCam) navNow.maneuverZoom else 0.0
                val zoomFor = { k: Double -> (followZoomForKmh(k) - if (navCam && k > 20) 0.7 else 0.0).let { b -> if (manW > 0.0 && MANEUVER_ZOOM > b) b + (MANEUVER_ZOOM - b) * manW else b } }
                if (holdUntil != 0L && System.currentTimeMillis() < holdUntil) return@withFrameMillis
                // Visszatérés tartás után, vagy a jelölő messzire ugrott (pl. nyitáskor már máshol vagyunk): odarepülünk, nem rántjuk át a képet
                val far = m.cameraPosition.target?.let { distanceMeters(LatLng(it.latitude, it.longitude), LatLng(s.lat, s.lng)) > PREDICT_SNAP_M } == true
                if (holdUntil != 0L || far) {
                    val to = s.goal()
                    holdUntil = 0; flying = true; flyAt = System.currentTimeMillis()
                    m.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(m.cameraPosition).target(MLatLng(to.lat, to.lng)).bearing(target).zoom(zoomFor(zoomKmh[0]))
                        .padding(0.0, padTop, 0.0, 0.0).build()), if (far) 1400 else 1000)
                    return@withFrameMillis
                }
                // Időalapú (képkocka-függetlenül egyenletes) simítás + 0,4°-os holttartomány: nincs lépcsőzés és remegés
                val nb = if (abs(angleDelta(bearing, target)) < 0.4) bearing else smoothAngle(bearing, target, 1 - Math.exp(-dt / 220.0))
                val c = m.cameraPosition.target!!
                // Dinamikus zoom: álló helyzetben és gyalog közel, autóval távolabb; a kézi nagyítás / kicsinyítés után a hold lejártával ide tér vissza
                val z = m.cameraPosition.zoom; val tz = zoomFor(zoomKmh[0])
                // A kamera belső margója: navigációnál fent (a jelölő lejjebb kerül), egyébként nulla – a tervező „mutasd az útvonalat” illesztése se maradjon benne
                val pad = m.cameraPosition.padding; val curTop = pad?.getOrNull(1) ?: 0.0
                val padNow = if (abs(curTop - padTop) < 1.0 && (pad?.let { it[0] == 0.0 && it[2] == 0.0 && it[3] == 0.0 } != false)) curTop else curTop + (padTop - curTop) * (1 - Math.exp(-dt / 300.0))
                // Navigációnál kicsit lágyabb követés (a manőver-zoom maga is folyamatosan, lineárisan változik)
                val zTau = if (navCam) 120.0 else ZOOM_EASE_MS
                val nz = if (abs(tz - z) < 0.005) z else z + (tz - z) * (1 - Math.exp(-dt / zTau))
                if (abs(c.latitude - s.lat) > 1e-8 || abs(c.longitude - s.lng) > 1e-8 || nb != bearing || nz != z || padNow != curTop || (pad != null && (pad[0] != 0.0 || pad[2] != 0.0 || pad[3] != 0.0)))
                    step(nowMs, CameraPosition.Builder(m.cameraPosition).target(MLatLng(s.lat, s.lng)).bearing(nb).zoom(nz)
                        .padding(0.0, padNow, 0.0, 0.0).build())
            } else if (o == "north" && abs(bearing) > 0.05)
                step(nowMs, CameraPosition.Builder(m.cameraPosition).bearing(smoothAngle(bearing, 0.0, 1 - Math.exp(-dt / 150.0))).build())
        } } finally { if (movedAt != 0L && !touching) runCatching { m.setCameraMoving(false) } }
    }
    // Egyszeri odaugrás (nyitáskor, pontos fix után): megvárja a jelölőt, majd lágyan odarepül; követést nem kapcsol be
    LaunchedEffect(focus?.n, ready, map) {
        val fr = focus ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect; if (!ready) return@LaunchedEffect
        val s = kotlinx.coroutines.withTimeoutOrNull(2000) { snapshotFlow { markers[fr.id] }.filterNotNull().first() } ?: return@LaunchedEffect
        flying = true; flyAt = System.currentTimeMillis()
        val to = s.goal()
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(MLatLng(to.lat, to.lng), FOCUS_ZOOM), 1200)
    }
    // Új követési kérés: lágy kameramozgással odacsúszik (a webes flyTo, 1,4 mp); a hold törlődik.
    // Zoom: a követett személy sebességéhez igazodik (followZoomForKmh).
    LaunchedEffect(follow?.request, follow?.id) {
        holdUntil = 0
        val f = followNow ?: run { flying = false; return@LaunchedEffect }
        val m = map; val s = markers[f.id]
        if (m == null || !ready || s == null) { flying = false; return@LaunchedEffect }
        peopleNow.firstOrNull { it.id == f.id }?.let { p -> zoomKmh[0] = if (p.stoppedSince != null) 0.0 else ((p.speed ?: 0.0) * 3.6).coerceAtLeast(0.0) }
        val target = if (orientNow == "heading") (headings[f.id] ?: m.cameraPosition.bearing) else 0.0
        flying = true; flyAt = System.currentTimeMillis()
        val navCam = navNow.active != null && peopleNow.any { it.id == f.id && it.isSelf }
        val padTop = if (navCam) view.height * (if (orientNow == "heading") 0.34 else 0.14) else 0.0
        val to = s.goal()
        m.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(MLatLng(to.lat, to.lng))
            .zoom(followZoomForKmh(zoomKmh[0]) - if (navCam && zoomKmh[0] > 20) 0.7 else 0.0).bearing(if (navCam && orientNow == "heading") (navNow.bearing ?: target) else target)
            .padding(0.0, padTop, 0.0, 0.0).build()), 1400)
    }

    Box(modifier) {
        AndroidView({ view }, Modifier.fillMaxSize())
        // Jelölők (profilkép, saját pulzáló gyűrű, irányjelző nyíl) a térkép fölött
        // Rögzített útvonalak: start és „most / vége” buborék (koppintásra adatlap)
        for (r in recs) key("rec-" + r.id) {
            recMarks[r.id]?.let { mk -> RecPins(r, mk) { at -> selected = null; selRec = r.id to MLatLng(at.lat, at.lng) } }
        }
        // Rajzolási sorrend: a követett személy legfelül, alatta a saját jelölő, legalul a többiek – egy helyen állva így a
        // követett (vagy a saját) jelölő látszik és koppintható, nem takarja el a másik
        val order = people.sortedBy { when { it.id == follow?.id -> 2; it.isSelf -> 1; else -> 0 } }
        for (p in order) key(p.id) {
            markers[p.id]?.let { st -> MapMarker(p, st, onLongPress = {
                hapticRing.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                selected = null; selRec = null; ringFor = p.id; ringOpen = true
            }) { if (ringFor == null) { selRec = null; selected = if (selected == p.id) null else p.id } } }
        }
        // Súgó-bemutató: ujjnyomás-kör a saját jelölőn (a hosszú nyomás „látszik”)
        val meState = people.firstOrNull { it.isSelf }?.let { markers[it.id] }
        if (meState != null && pressAnim.value > 0f) Box(Modifier.fillMaxSize()) {
            Box(Modifier.size(64.dp).graphicsLayer {
                translationX = meState.sx - size.width / 2f; translationY = meState.sy - size.height / 2f
                val v = pressAnim.value; scaleX = .55f + .45f * v; scaleY = scaleX; alpha = .9f * v
            }.background(androidx.compose.ui.graphics.Color.White.copy(alpha = .28f), CircleShape).border(2.dp, androidx.compose.ui.graphics.Color.White.copy(alpha = .6f), CircleShape))
        }
        // Hosszú nyomásra: színválasztó kör a jelölő körül (a buborék helyett)
        val ringPerson = people.firstOrNull { it.id == ringFor }
        val ringState = ringFor?.let { markers[it] }
        if (ringPerson != null && ringState != null) key("ring-" + ringPerson.id) {
            ColorRing(ringPerson, ringState, ringOpen, onPick = { c ->
                if (c.isNotEmpty()) appGraph.setPersonColor(if (ringPerson.isSelf) hu.ourplace.app.domain.SELF_COLOR_KEY else ringPerson.id, c)
                ringOpen = false
            }, onClosed = { ringFor = null })
        } else if (ringFor != null) SideEffect { ringFor = null }
        val bp = bubblePos; val sel = selected
        val person = people.firstOrNull { it.id == sel }
        if (bp != null && person != null) PersonBubbleHost(person, people, bp, bubbleBelow, addressAllowed, onAllowAddress,
            route = route, roadBusy = roadBusy, roadFailed = roadFailed, onRoad = { roadWanted = person.id; roadFailed = false }, onNavigate = { onNavigateTo(person) })
        val rp = recBubblePos; val sr = selRec
        val recSel = recs.firstOrNull { it.id == sr?.first }
        if (rp != null && recSel != null) BubbleHost(recSel.id, rp, recBubbleBelow) { RecBubble(recSel, recActions) }
    }
}
