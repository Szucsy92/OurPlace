// ══════════════════════════════════════════════════════════════════════════════
// MeasureLog.kt — Mérésnapló formátuma
//
// A szűrő-hangoláshoz rögzített mérés JSON Lines sorai, minimális JSON-kódoló és a megosztás előtti
// anonimizálás.
//
// Részei:
//   • Sorfajták leírása
//   • Jsonl – kódolás/olvasás
//   • Sor-előállítók (meta, reset, fix, out, gnss, spot, scan, wifi, label, stop)
//   • anonymizeMeasureLines
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.*

/*
 * Mérésnapló: a drift-szűrő terepi bemenetei JSON Lines formában, hogy a szűrő visszajátszható és mérhető legyen.
 * Tiszta, platformfüggetlen kód (nincs Android / org.json): a telefon írja, megosztás előtt anonimizálja.
 *
 * Sorok ("k" = fajta):
 *   meta  {k,v,start,app,device,anon, max…/min… elvárások}
 *   reset {k,t,seedLat?,seedLng?,seedAt?}  új szűrő; az előző futás horgonyát tippként kapta (DriftFilter.seedAnchor)
 *   fix   {k,t,lat,lng,acc,spd,sacc,brg,at,src,step,still,walk,head,int}
 *         a szűrőnek átadott nyers fix; step = a szűrőnek adott járás-bizonyíték, still = gyorsulásmérős mozdulatlanság,
 *         walk = gyorsulásmérős járásminta, head = iránytű (valódi észak), int = GPS-intervallum (ms)
 *   out   {k,t,lat,lng,mode,plat?,plng?}  a felvételkori szűrő kimenete (plat/plng: saját helyek korrekciója után)
 *   gnss  {k,t,used,seen,cn0}  műholdak: fixben használt / látott, a 4 legerősebb használt jel átlagos jel/zaj aránya (dB-Hz)
 *   spot  {k,t,place,spot,lat,lng,r,be?,bn?,wifi}  saját hely pontja (r = a hely sugara, be/bn = tanult GPS-eltérés, wifi = tanult minta)
 *   scan  {k,t,aps}  Wi-Fi-felmérés: "hash:dBm,…" (telepítésenként sózott hash)
 *   wifi  {k,t,place?,spot?,score}  a Wi-Fi-felismerés döntése a felmérés után
 *   label {k,t,l}   a felhasználó jelölése: still_in | still_out | walk | vehicle | none
 *   stop  {k,t}     a követés leállt
 */

const val MEASURE_VERSION = 1
val MEASURE_LABELS = listOf("still_in", "still_out", "walk", "vehicle", "none")

/** Minimális JSON a lapos (beágyazás nélküli) naplósorokhoz: szám, szöveg, logikai érték, null. */
object Jsonl {
    /** Egy sor JSON-kódolása (rendezett kulcsokkal). */
    fun encode(m: Map<String, Any?>): String = buildString {
        append('{'); var first = true
        for ((k, v) in m) {
            if (v == null) continue
            if (!first) append(','); first = false
            str(k); append(':')
            when (v) {
                is String -> str(v)
                is Boolean -> append(v)
                is Int, is Long -> append(v.toString())
                is Number -> { val d = v.toDouble(); if (d.isFinite()) append(d.toString()) else append("null") }
                else -> str(v.toString())
            }
        }
        append('}')
    }

    /** JSON-szöveg escape-elése. */
    private fun StringBuilder.str(s: String) {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n"); c == '\r' -> append("\\r"); c == '\t' -> append("\\t")
            c < ' ' -> append("\\u").append(String.format("%04x", c.code))
            else -> append(c)
        }
        append('"')
    }

    /** Hibás / csonka sor (pl. a telefon leállt írás közben) → null, a sor kimarad. */
    fun decode(line: String): Map<String, Any?>? {
        val p = P(line.trim())
        return runCatching {
            p.ws(); p.expect('{'); val out = LinkedHashMap<String, Any?>()
            p.ws()
            if (p.peek() == '}') { p.i++; return@runCatching out }
            while (true) {
                p.ws(); val k = p.string(); p.ws(); p.expect(':'); p.ws()
                out[k] = p.value(); p.ws()
                when (p.next()) { ',' -> continue; '}' -> break; else -> error("json") }
            }
            p.ws(); require(p.i == p.s.length); out
        }.getOrNull()
    }

    /** Egyszerű JSON-olvasó (a mérésnapló sorainak beolvasásához). */
    private class P(val s: String) {
        var i = 0
        fun peek() = s[i]
        fun next() = s[i++]
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun expect(c: Char) { require(next() == c) }
        fun string(): String {
            expect('"'); val b = StringBuilder()
            while (true) {
                val c = next()
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> when (val e = next()) {
                        '"', '\\', '/' -> b.append(e); 'n' -> b.append('\n'); 'r' -> b.append('\r'); 't' -> b.append('\t')
                        'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                        'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> error("escape")
                    }
                    else -> b.append(c)
                }
            }
        }
        fun value(): Any? = when (peek()) {
            '"' -> string()
            't' -> { require(s.startsWith("true", i)); i += 4; true }
            'f' -> { require(s.startsWith("false", i)); i += 5; false }
            'n' -> { require(s.startsWith("null", i)); i += 4; null }
            else -> {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
                val t = s.substring(st, i)
                if (t.any { it == '.' || it == 'e' || it == 'E' }) t.toDouble() else t.toLongOrNull() ?: t.toDouble()
            }
        }
    }
}

/** Szám kiolvasása (véges). */
private fun Map<String, Any?>.d(k: String) = (this[k] as? Number)?.toDouble()?.takeIf { it.isFinite() }
/** Egész kiolvasása. */
private fun Map<String, Any?>.l(k: String) = (this[k] as? Number)?.toLong()
/** Szöveg kiolvasása. */
private fun Map<String, Any?>.s(k: String) = this[k] as? String

// ───────── Sorok előállítása (a telefonon) ─────────

/** Napló-fejléc (kezdés, app-verzió, eszköz). */
fun measureMetaLine(start: Long, app: String, device: String): String =
    Jsonl.encode(linkedMapOf("k" to "meta", "v" to MEASURE_VERSION, "start" to start, "app" to app, "device" to device, "anon" to false))

/** Szűrő-alaphelyzet sor. */
fun measureResetLine(t: Long, seed: LatLng?, seedAt: Long?): String =
    Jsonl.encode(linkedMapOf("k" to "reset", "t" to t, "seedLat" to seed?.lat, "seedLng" to seed?.lng, "seedAt" to seed?.let { seedAt }))

/** Nyers fix sor. */
fun measureFixLine(t: Long, raw: RawFix, physicallyStill: Boolean?, walking: Boolean?, heading: Double?, intervalMs: Long?): String =
    Jsonl.encode(linkedMapOf("k" to "fix", "t" to t, "lat" to raw.lat, "lng" to raw.lng, "acc" to raw.acc, "spd" to raw.speed, "sacc" to raw.speedAcc,
        "brg" to raw.bearing, "at" to raw.at, "src" to raw.src, "step" to raw.stepping, "still" to physicallyStill, "walk" to walking,
        "head" to heading?.let { round(it * 10) / 10 }, "int" to intervalMs))

/** Szűrt kimenet sor. */
fun measureOutLine(t: Long, f: FilteredFix, placed: LatLng?): String =
    Jsonl.encode(linkedMapOf("k" to "out", "t" to t, "lat" to f.lat, "lng" to f.lng, "mode" to f.mode, "plat" to placed?.lat, "plng" to placed?.lng))

/** GNSS-állapot sor. */
fun measureGnssLine(t: Long, used: Int, seen: Int, cn0: Double?): String =
    Jsonl.encode(linkedMapOf("k" to "gnss", "t" to t, "used" to used, "seen" to seen, "cn0" to cn0?.let { round(it * 10) / 10 }))

/** Saját hely pontja sor. */
fun measureSpotLine(t: Long, p: Place, s: Spot): String =
    Jsonl.encode(linkedMapOf("k" to "spot", "t" to t, "place" to p.id, "spot" to s.id, "lat" to s.lat, "lng" to s.lng, "r" to p.radius,
        "be" to s.bias?.e, "bn" to s.bias?.n, "wifi" to encodeWifiPrint(s.wifi)))
/** Wi-Fi-keresés sor. */
fun measureScanLine(t: Long, scan: Map<String, Int>): String = Jsonl.encode(linkedMapOf("k" to "scan", "t" to t, "aps" to encodeScan(scan)))
/** Wi-Fi-felismerés sor. */
fun measureWifiLine(t: Long, hit: WifiHit?, best: Double): String =
    Jsonl.encode(linkedMapOf("k" to "wifi", "t" to t, "place" to hit?.placeId, "spot" to hit?.spotId, "score" to round(best * 1000) / 1000))

/** Címke sor. */
fun measureLabelLine(t: Long, label: String): String = Jsonl.encode(linkedMapOf("k" to "label", "t" to t, "l" to label))
/** Megállás sor. */
fun measureStopLine(t: Long): String = Jsonl.encode(linkedMapOf("k" to "stop", "t" to t))

// ───────── Anonimizálás (megosztás előtt) ─────────

private const val M_PER_DEG_LAT = 110540.0
private const val M_PER_DEG_LNG = 111320.0

/**
 * A helyet egy véletlen pontra, az időt véletlen napokkal tolja el. A szűrő síkbeli méterei pontosan megmaradnak
 * (ugyanazzal az ekvirektanguláris vetítéssel, mint a DriftFilter), így a visszajátszás eredménye változatlan.
 * A szélesség ±45°-on belül marad, hogy a vetítés torzítása a mérés kiterjedésén elhanyagolható legyen.
 */
fun anonymizeMeasureLines(lines: List<String>, random: java.util.Random = java.security.SecureRandom()): List<String> {
    val maps = lines.mapNotNull { Jsonl.decode(it) }
    val origin = maps.firstOrNull { it.s("k") == "fix" }?.let { LatLng(it.d("lat")!!, it.d("lng")!!) } ?: return maps.map { Jsonl.encode(it) }
    val fake = LatLng(-45 + random.nextDouble() * 90, -170 + random.nextDouble() * 340)
    val cosR = cos(Math.toRadians(origin.lat)); val cosF = cos(Math.toRadians(fake.lat))
    val dt = (30L + random.nextInt(3000)) * 86_400_000L * (if (random.nextBoolean()) 1 else -1)
    /** Koordináta eltolása (névtelenítés megosztáskor). */
    fun move(la: Double, ln: Double): Pair<Double, Double> {
        val x = (ln - origin.lng) * cosR * M_PER_DEG_LNG; val y = (la - origin.lat) * M_PER_DEG_LAT
        return (fake.lat + y / M_PER_DEG_LAT) to (fake.lng + x / (cosF * M_PER_DEG_LNG))
    }
    // A Wi-Fi-azonosítók (már sózott hash-ek) új, véletlen kulccsal újra-hash-elve: az egyezések megmaradnak, a telefonon tárolt minta nem azonosítható
    val key = ByteArray(16).also { random.nextBytes(it) }
    /** Azonosító újrakódolása (névtelenítés). */
    fun rehash(id: String) = java.security.MessageDigest.getInstance("SHA-256").run { update(key); digest(id.toByteArray()).take(8).joinToString("") { "%02x".format(it) } }
    return maps.map { src ->
        val m = LinkedHashMap(src)
        m.s("aps")?.let { a -> m["aps"] = encodeScan(decodeScan(a).mapKeys { rehash(it.key) }) }
        if (m.s("k") == "spot") m.s("wifi")?.let { w -> m["wifi"] = encodeWifiPrint(decodeWifiPrint(w).mapKeys { rehash(it.key) }) }
        for ((a, b) in listOf("lat" to "lng", "seedLat" to "seedLng", "plat" to "plng")) {
            val la = m.d(a); val ln = m.d(b)
            if (la != null && ln != null) { val (x, y) = move(la, ln); m[a] = x; m[b] = y }
        }
        for (k in listOf("t", "at", "seedAt", "start")) m.l(k)?.let { m[k] = it + dt }
        if (m.s("k") == "meta") { m["anon"] = true; m.remove("device") }
        Jsonl.encode(m)
    }
}
