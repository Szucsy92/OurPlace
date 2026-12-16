// ══════════════════════════════════════════════════════════════════════════════
// Speech.kt — A navigáció magyar bemondásai
//
// Saját, rövid és nem ismétlődő mondatok a manőverekből: „Haladjon tovább a Csillagfény utcán 2 kilométert, majd
// forduljon jobbra a Fő utca felé.” – előre jelzés 3 és 1 kilométerrel (gyors úton), városban pár száz méterrel, a
// manőver pontján egy rövid felszólítás. Autópályán felhajtó / lehajtó (kijárat száma, irány), körforgalomnál a
// kijárat sorszáma. A névelő (a / az) és a ragok (utcán, úton, az M7-es autópályán) a név alapján.
//
// Részei:
//   • névelő, rag: article / onRoad / toward
//   • actionPhrase – mit kell tenni (táv nélkül)
//   • continuePhrase – „Haladjon tovább …, majd …”
//   • Stage / nextStage – mikor mit mondjunk (egy manőverhez minden szakasz egyszer)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.roundToInt

private const val VOWELS = "aáeéiíoóöőuúüű"
private val REF = Regex("^([MmEe])\\s?(\\d{1,3})$")
private val NUM = Regex("^\\d{1,5}$")

/** „a” vagy „az” a szó kiejtése szerint (az M7 = „em-hét”, az 5-ös = „ötös”, az 1-es = „egyes”). */
fun article(word: String): String {
    val w = word.trim(); if (w.isEmpty()) return "a"
    if (REF.matches(w)) return "az"                                // M → „em”, E → „e”
    // „M7 autópálya”, „E71 út”, „M0-s”: a szó elején útszám – az M „em”, az E „e”
    if (REF_START.containsMatchIn(w)) return "az"
    // számok: 1 (egy), 1000–1999 (ezer…), 5… (öt…) magánhangzóval kezdődik; 10–19 (tíz…), 100–199 (száz…) nem
    if (NUM.matches(w)) return numArticle(w)
    // számmal kezdődő név: „56-os főút”, „84106-os út”, „2. kerület”, „9 utca” – a kezdő szám kiejtése dönt
    LEAD_NUM.find(w)?.let { return numArticle(it.value) }
    return if (w[0].lowercaseChar() in VOWELS) "az" else "a"
}

private val REF_START = Regex("^[MmEe]\\s?\\d{1,3}(?=\\D|$)")
private val LEAD_NUM = Regex("^\\d{1,5}")
/** Névelő számhoz (a / az: „az 1.”, „a 2.”). */
private fun numArticle(w: String): String = when { w[0] == '5' -> "az"; w[0] == '1' && (w.length == 1 || w.length == 4) -> "az"; else -> "a" }

/** Sorszámnév: első, második … nyolcadik, utána „9.”; a névelő a kiejtés szerint („az első”, „a második”, „az ötödik”, „a 9.”). */
fun ordinalWithArticle(n: Int): String {
    val ord = ORD.getOrNull(n - 1) ?: "$n."
    return "${article(ord)} $ord"
}

/** Útjelző táblákról átvett „felé” cél: útszám / út / utca neve névelővel („az M7 felé”, „a Fő utca felé”), településnév névelő nélkül („Budapest felé”). */
fun signToward(name: String): String {
    val n = name.trim()
    val low = n.lowercase()
    val road = REF_START.containsMatchIn(n) || NUM.matches(n) || ROAD_WORDS.any { low.endsWith(" $it") || low == it }
    return if (road) toward(n) else "$n felé"
}
private val ROAD_WORDS = listOf("utca", "út", "körút", "útja", "tér", "tere", "sor", "sétány", "köz", "rakpart", "híd", "fasor", "autópálya", "főút", "gyorsforgalmi út", "körgyűrű")

/** Számnév-képző: 7 → „es” (hetes), 8 → „as” (nyolcas), 10 → „es” (tízes)… */
private fun numSuffix(n: String): String {
    val d = n.trimStart('0').ifEmpty { "0" }
    val last = d.last()
    if (last != '0') return when (last) { '3', '8' -> "as"; '5' -> "ös"; '6' -> "os"; else -> "es" }
    val tens = d.dropLast(1).lastOrNull() ?: return "es"
    if (d.endsWith("00")) return if (d.endsWith("000")) "es" else "as"
    return when (tens) { '2', '3', '6', '8' -> "as"; else -> "es" }
}

/** Útszám melléknévként: „M7” → „M7-es”, „8” → „8-as”. */
private fun refAdj(ref: String): String? {
    REF.find(ref.trim())?.let { m -> return "${m.groupValues[1].uppercase()}${m.groupValues[2]}-${numSuffix(m.groupValues[2])}" }
    if (NUM.matches(ref.trim())) return "${ref.trim()}-${numSuffix(ref.trim())}"
    return null
}

/** „a Csillagfény utcán”, „az M7-es autópályán”, „a 8-as úton”; null, ha a ragot nem tudjuk biztosan. */
fun onRoad(name: String): String? {
    val n = name.trim(); if (n.isEmpty()) return null
    refAdj(n)?.let { adj -> return "${article(n)} $adj ${if (n.uppercase().startsWith("M")) "autópályán" else "úton"}" }
    val low = n.lowercase()
    val sfx = listOf("utca" to "utcán", "körút" to "körúton", "út" to "úton", "útja" to "útján", "tér" to "téren", "tere" to "terén",
        "sor" to "soron", "sétány" to "sétányon", "köz" to "közön", "rakpart" to "rakparton", "híd" to "hídon", "fasor" to "fasoron",
        "dűlő" to "dűlőn", "lejtő" to "lejtőn", "park" to "parkon", "körönd" to "köröndön", "árok" to "árkon", "liget" to "ligeten",
        "ösvény" to "ösvényen", "lakótelep" to "lakótelepen", "átjáró" to "átjárón", "felüljáró" to "felüljárón", "sikátor" to "sikátoron",
        "udvar" to "udvaron", "gát" to "gáton", "lépcső" to "lépcsőn", "sugárút" to "sugárúton", "major" to "majoron", "telep" to "telepen")
    for ((end, on) in sfx) if (low.endsWith(" $end") || low == end) return "${article(n)} ${n.dropLast(end.length)}$on"
    return null
}

/** „a Fő utca felé”, „az M0 felé” – rag nélkül, minden névvel helyes. */
fun toward(name: String): String = "${article(name)} ${name.trim()} felé"

/** A manőver célja (utcanév vagy útszám). */
private fun target(m: Maneuver): String? = m.streetName ?: m.ref

/**
 * Bemondási mód: INFO – nevekkel, irányokkal (utca, útszám, kijárat száma, település); NORMAL (alap) – a nevet csak
 * a továbbhaladásnál, egyszer mondja, a manővereknél csak az irányt; NAV – csak az irány és a táv (3 km, 1 km, ott).
 */
enum class VoiceMode(val key: String, val label: String) {
    INFO("info", "Informatív"), NORMAL("normal", "Normál"), NAV("nav", "Navigáció");
    /** A következő hangmód (körbe). */
    fun next() = entries[(ordinal + 1) % entries.size]
    companion object { fun of(k: String?) = entries.firstOrNull { it.key == k } ?: NORMAL }
}

/** Mit kell tenni ennél a manővernél (táv nélkül, kisbetűvel kezdve). `names`: utca / útszám / kijárat / település is (informatív mód). */
fun actionPhrase(m: Maneuver, names: Boolean = true, prev: Maneuver? = null): String {
    exitSide(m, prev)?.let { side -> return exitPhrase(m, side, names) }
    if (m.type == 26) return roundaboutPhrase(m, names, inRoundabout = true)
    if (!names) return bareAction(m)
    val t = target(m)
    val to = t?.let { " ${toward(it)}" } ?: ""
    return when (m.type) {
        4, 5, 6 -> when (m.type) { 5 -> "megérkezik, az úti cél jobb oldalon lesz"; 6 -> "megérkezik, az úti cél bal oldalon lesz"; else -> "megérkezik az úti célhoz" }
        9 -> "tartson jobbra$to"; 10 -> "forduljon jobbra$to"; 11 -> "forduljon élesen jobbra$to"
        16 -> "tartson balra$to"; 15 -> "forduljon balra$to"; 14 -> "forduljon élesen balra$to"
        12, 13 -> "forduljon vissza"
        17, 18, 19 -> {
            val side = when (m.type) { 18 -> " jobbra"; 19 -> " balra"; else -> "" }
            "hajtson fel$side a felhajtóra" + (m.ref?.let { " ${toward(it)}" } ?: m.toward?.let { " ${signToward(it)}" } ?: to)
        }
        20, 21 -> {
            val n = m.exitNo?.substringBefore(',')?.trim()?.takeWhile { it.isDigit() }.orEmpty()
            (if (n.isNotEmpty()) "hajtson le ${article(n)} $n-${numSuffix(n)} kijáraton" else "hajtson le a kijáraton") + (m.toward?.let { " ${signToward(it)}" } ?: to)
        }
        22 -> "haladjon egyenesen$to"; 23 -> "tartson jobbra$to"; 24 -> "tartson balra$to"
        25, 37, 38 -> "csatlakozzon a forgalomhoz" + (m.ref?.let { " ${onRoad(it) ?: toward(it)}" } ?: "")
        26 -> if (m.exitCount > 0) "a körforgalomból ${ordinalWithArticle(m.exitCount)} kijáraton hajtson ki$to" else "hajtson be a körforgalomba"
        27 -> "hajtson ki a körforgalomból$to"
        28 -> "hajtson fel a kompra"; 29 -> "hajtson le a kompról"
        else -> "haladjon tovább$to"
    }
}

/**
 * Autópálya / gyorsút elhagyása: a tervező ezt gyakran „tartson jobbra”-ként adja; ha a manőver kijárat (táblaszám,
 * irány-tábla, vagy autópályáról / gyorsútról tér le), „hajtson ki a jobb oldali kijáraton” lesz belőle. Visszaad: "jobb" / "bal" / null.
 */
fun exitSide(m: Maneuver, prev: Maneuver?): String? {
    val right = m.type in setOf(9, 20, 23); val left = m.type in setOf(16, 21, 24)
    if (!right && !left) return null
    val fromFast = prev?.ref?.let { it.startsWith("M") || it.startsWith("E") } == true
    // autópályáról másik autópályára (pl. M0 → M7) nem „kijárat”, hanem „tartson jobbra”
    val ontoFast = m.ref?.let { it.startsWith("M") || it.startsWith("E") } == true
    val leaving = m.type == 20 || m.type == 21 || (!ontoFast && (m.exitNo != null || fromFast))
    return if (!leaving) null else if (right) "jobb" else "bal"
}

/** Kihajtás-mondat (körforgalom / lehajtó). */
private fun exitPhrase(m: Maneuver, side: String, names: Boolean): String {
    if (!names) return "hajtson ki a $side oldali kijáraton"
    val n = m.exitNo?.substringBefore(',')?.trim()?.takeWhile { it.isDigit() }.orEmpty()
    val no = if (n.isNotEmpty()) " $n-${numSuffix(n)}" else ""
    val to = m.toward?.let { " ${signToward(it)}" } ?: target(m)?.let { " ${toward(it)}" } ?: ""
    return "hajtson ki a $side oldali$no kijáraton$to"
}

private val ORD = listOf("első", "második", "harmadik", "negyedik", "ötödik", "hatodik", "hetedik", "nyolcadik")
/** Körforgalom: „hajtson ki a második kijáraton” (előre jelzésnél „a körforgalomban …”). */
fun roundaboutPhrase(m: Maneuver, names: Boolean, inRoundabout: Boolean): String {
    if (m.exitCount <= 0) return "hajtson be a körforgalomba"
    val to = if (names) target(m)?.let { " ${toward(it)}" } ?: "" else ""
    // névelő a sorszám szerint: „az első”, „a második”, „a harmadik”, „a negyedik”, „az ötödik”…
    return (if (inRoundabout) "a körforgalomban " else "") + "hajtson ki ${ordinalWithArticle(m.exitCount)} kijáraton$to"
}

/** Csak az irány, nevek nélkül: „forduljon jobbra”, „hajtson le a jobb oldali kijáraton”, „a körforgalomból a 2. kijáraton hajtson ki”. */
private fun bareAction(m: Maneuver): String = when (m.type) {
    4, 5, 6 -> when (m.type) { 5 -> "megérkezik, az úti cél jobb oldalon lesz"; 6 -> "megérkezik, az úti cél bal oldalon lesz"; else -> "megérkezik az úti célhoz" }
    9, 23 -> "tartson jobbra"; 10 -> "forduljon jobbra"; 11 -> "forduljon élesen jobbra"
    16, 24 -> "tartson balra"; 15 -> "forduljon balra"; 14 -> "forduljon élesen balra"
    12, 13 -> "forduljon vissza"
    17 -> "hajtson fel a felhajtóra"; 18 -> "hajtson fel jobbra a felhajtóra"; 19 -> "hajtson fel balra a felhajtóra"
    20 -> "hajtson le a jobb oldali kijáraton"; 21 -> "hajtson le a bal oldali kijáraton"
    22 -> "haladjon egyenesen"
    25, 37, 38 -> "csatlakozzon a forgalomhoz"
    26 -> if (m.exitCount > 0) "a körforgalomból ${ordinalWithArticle(m.exitCount)} kijáraton hajtson ki" else "hajtson be a körforgalomba"
    27 -> "hajtson ki a körforgalomból"
    28 -> "hajtson fel a kompra"; 29 -> "hajtson le a kompról"
    else -> "haladjon tovább"
}

/** Nagy kezdőbetű. */
fun cap(s: String) = s.replaceFirstChar { it.uppercase() }

/** „Haladjon tovább a Csillagfény utcán 2 kilométert, majd forduljon jobbra a Fő utca felé.” */
fun continuePhrase(current: Maneuver?, distM: Double, next: Maneuver, sayRoad: Boolean = true, names: Boolean = true, prevOfNext: Maneuver? = current): String {
    // Normál mód: „Haladjon tovább egyenesen a Kossuth utcán, majd forduljon jobbra.” – utcanévvel (ha még nem hangzott el),
    // de útszám (84106-os út…) és táv nélkül; körforgalomnál a kijárat sorszámával.
    if (!names) {
        val street = if (sayRoad) current?.streetName?.let { onRoad(it) } else null
        // A következő manőver mindig a távolságával hangzik el („…, majd 1,5 kilométer múlva hajtson ki a jobb oldali kijáraton.”),
        // hogy a „majd” ne tűnjön azonnalinak, és a később jövő „1 kilométer múlva …” ne legyen meglepetés
        val dist = if (distM >= 60) "${spokenDist(distM)} " else ""
        // Messzi manővert (3 km fölött, pl. autópályán 47 km múlva) nem jelzünk előre: azt a 3 km / 1 km bemondás hozza
        if (distM > FAR_NEXT_M) return listOfNotNull("Haladjon tovább egyenesen", street).joinToString(" ") + "."
        return listOfNotNull("Haladjon tovább egyenesen", street).joinToString(" ") + ", majd $dist${actionPhrase(next, false, prevOfNext)}."
    }
    val on = if (!sayRoad) (if (distM >= 950) "egyenesen" else null) else current?.let { c -> (c.streetName ?: c.ref)?.let { onRoad(it) } }
    val how = if (distM >= 950) "${kmWords(distM)}t" else null           // „2 kilométert”
    val head = listOfNotNull("Haladjon tovább", on, how).joinToString(" ")
    if (distM > FAR_NEXT_M) return "$head."
    val then = if (distM < 950) "majd ${spokenDist(distM)} ${actionPhrase(next, names, prevOfNext)}" else "majd ${actionPhrase(next, names, prevOfNext)}"
    return "$head, $then."
}

/** Ennél messzebbi következő manővert a „haladjon tovább” mondat nem említ. */
const val FAR_NEXT_M = 3000.0

/** Kilométer szóban (bemondáshoz). */
private fun kmWords(m: Double): String {
    val k = (m / 500).roundToInt() / 2.0
    return if (m >= 10_000) "${(m / 1000).roundToInt()} kilométer" else (if (k % 1.0 == 0.0) "${k.toInt()}" else "${k.toInt()},5") + " kilométer"
}

// ───────── Mikor mit mondjunk ─────────
/** Bemondási szakaszok egy manőverhez; mindegyik legfeljebb egyszer hangzik el. */
enum class Stage { CONTINUE, KM3, KM1, SHORT, NOW }

/**
 * A következő bemondás (ha esedékes). `done`: a már elhangzott szakaszok ennél a manővernél. `fast`: gyors úton
 * vagyunk (3 és 1 km-es előre jelzés), `slow`: gyalog / kerékpár.
 */
fun nextStage(dist: Double, speedMs: Double, fast: Boolean, slow: Boolean, done: Set<Stage>, mode: VoiceMode = VoiceMode.NORMAL): Stage? {
    val now = if (slow) 18.0 else maxOf(30.0, speedMs * 4)
    val short = if (slow) 90.0 else maxOf(220.0, speedMs * 13)
    // Széles ablakok: zsebben ritkább / pontatlanabb fixnél se maradjon ki (egyszer, a határ átlépése után bármikor)
    return when {
        dist <= now -> Stage.NOW.takeIf { it !in done }
        Stage.CONTINUE !in done && mode != VoiceMode.NAV -> Stage.CONTINUE
        !slow && fast && dist in 1250.0..3150.0 && Stage.KM3 !in done -> Stage.KM3
        !slow && dist in maxOf(short, 380.0)..1150.0 && Stage.KM1 !in done && (fast || speedMs > 11) -> Stage.KM1
        dist <= short && dist > now * 1.8 && Stage.SHORT !in done && Stage.KM1 !in done -> Stage.SHORT
        else -> null
    }
}

// ───────── Navigációs tábla (rövid, lényegre törő) ─────────
/**
 * A tábla szövege: fő sor a teendő röviden („Hajtson ki a 2. kijáraton”, „Hajtson ki a jobb oldali kijáraton”,
 * „Forduljon balra”), mellék sor a részletek (útszám, kijárat száma, irány, utca) – ez lehet levágva.
 */
fun bannerText(m: Maneuver, prev: Maneuver?): Pair<String, String?> {
    val toward = m.toward?.let { signToward(it) }
    return when {
        m.type == 26 && m.exitCount > 0 -> "Hajtson ki ${article(m.exitCount.toString())} ${m.exitCount}. kijáraton" to listOfNotNull(target(m), toward).joinToString(" · ").ifEmpty { null }
        m.type == 26 -> "Hajtson be a körforgalomba" to target(m)
        exitSide(m, prev) != null -> cap(exitPhrase(m, exitSide(m, prev)!!, false)) to
            listOfNotNull(m.exitNo?.substringBefore(',')?.trim()?.let { "$it. kijárat" }, toward ?: target(m)).joinToString(" · ").ifEmpty { null }
        else -> cap(bareAction(m)) to listOfNotNull(target(m), toward).joinToString(" · ").ifEmpty { null }
    }
}
