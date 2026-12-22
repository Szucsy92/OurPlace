// ══════════════════════════════════════════════════════════════════════════════
// SmoothRaster.kt — Remegésmentes műholdkép követés közben
//
// A MapLibre a raszteres csempéket (műholdkép, légifotó) álló kameránál egész képpontokra igazítja, hogy élesek legyenek; mozgó
// kameránál nem. A követés képkockánként áthelyezi a kamerát (moveCamera), amit a motor álló kamerának lát: a kép így egész
// képpontonként lépkedett a folyamatosan mozgó jelölő alatt (sűrű kijelzőn egy lépés több valódi képpont). Ez a segéd jelzi a
// motornak, hogy a kamera mozog. A MapLibre csomagjában van, mert a jelzés csak onnan érhető el.
//
// Részei:
//   • setCameraMoving – mozgás jelzése a térképmotornak
// ══════════════════════════════════════════════════════════════════════════════

package org.maplibre.android.maps

/** Jelzés a térképmotornak: a kamera folyamatosan mozog ([on]), ezért a raszterkép ne ugorjon egész képpontokra. */
fun MapLibreMap.setCameraMoving(on: Boolean) = getTransform().setGestureInProgress(on)
