// ══════════════════════════════════════════════════════════════════════════════
// MapMath.kt — Térképes matematika
//
// Koordináta-típus és geometriai segédek: távolság, irányszög, szögsimítás, animációidő, követési zoom.
//
// Részei:
//   • LatLng
//   • bearingDegrees / distanceMeters
//   • lerpPoint / animationDurationMs
//   • angleDelta / smoothAngle / headingFromTrack
//   • followZoomForKmh
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.*

/** Földrajzi pont. */
data class LatLng(val lat: Double, val lng: Double)

/** Irányszög (fok, 0 = észak, óramutató járása szerint) két pont között. */
fun bearingDegrees(a: LatLng, b: LatLng): Double {
    val fi1 = Math.toRadians(a.lat); val fi2 = Math.toRadians(b.lat)
    val dl = Math.toRadians(b.lng - a.lng)
    val y = sin(dl) * cos(fi2)
    val x = cos(fi1) * sin(fi2) - sin(fi1) * cos(fi2) * cos(dl)
    return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
}

/** Pont két pont között (k: 0..1). */
fun lerpPoint(a: LatLng, b: LatLng, k: Double): LatLng {
    val t = k.coerceIn(0.0, 1.0)
    return LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
}

/** A jelölő animációjának hossza a két mérés időkülönbsége szerint. */
fun animationDurationMs(prevT: Long?, nextT: Long): Long =
    // 25%-kal hosszabb a mérések közti időnél: a következő fix még az animáció közben érkezik, így a jelölő nem áll meg és nem lép
    if (prevT == null) 800 else ((nextT - prevT) * 5 / 4).coerceIn(500, 2500)

/** Távolság méterben (haversine). */
fun distanceMeters(a: LatLng, b: LatLng): Double {
    val r = 6371000.0
    val dLat = Math.toRadians(b.lat - a.lat); val dLng = Math.toRadians(b.lng - a.lng)
    val s = sin(dLat / 2).pow(2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLng / 2).pow(2)
    return 2 * r * asin(min(1.0, sqrt(s)))
}

/** Előjeles szögkülönbség (-180..180). */
fun angleDelta(from: Double, to: Double): Double = ((((to - from) % 360) + 540) % 360) - 180

/** Szög simítása a legrövidebb úton. */
fun smoothAngle(current: Double, target: Double, factor: Double): Double =
    current + angleDelta(current, target) * factor.coerceIn(0.0, 1.0)

/** Haladási irány a nyomvonalból (legalább minMeters elmozdulásból). */
fun headingFromTrack(points: List<LatLng>, minMeters: Double = 3.0): Double? {
    val last = points.lastOrNull() ?: return null
    for (i in points.size - 2 downTo 0) if (distanceMeters(points[i], last) >= minMeters) return bearingDegrees(points[i], last)
    return null
}
/** Követési kamera-zoom a sebesség (km/h) függvényében: állva / gyalog közel (az út két oldalán az épületek látszanak), autóval távolabb (a környezet látszik). */
fun followZoomForKmh(kmh: Double): Double {
    val knots = listOf(0.0 to 17.4, 5.0 to 17.0, 15.0 to 16.3, 30.0 to 15.7, 50.0 to 15.2, 90.0 to 14.4, 130.0 to 13.8)
    if (!kmh.isFinite() || kmh <= knots.first().first) return knots.first().second
    if (kmh >= knots.last().first) return knots.last().second
    val i = knots.indexOfLast { it.first <= kmh }
    val (x0, y0) = knots[i]; val (x1, y1) = knots[i + 1]
    return y0 + (y1 - y0) * (kmh - x0) / (x1 - x0)
}
