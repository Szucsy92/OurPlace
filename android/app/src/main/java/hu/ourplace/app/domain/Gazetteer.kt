// ══════════════════════════════════════════════════════════════════════════════
// Gazetteer.kt — Magyar települések és irányítószámok (a telefonon, hálózat nélkül)
//
// A build a GeoNames irányítószám-listájából (CC BY 4.0) tömör táblát tesz az appba (assets/hu_places.tsv):
// irányítószám, település, középpont. Ebből azonnal (0 ms, internet nélkül): „8100” → Várpalota, „várpalota” →
// település-e és hol a közepe. A helykeresés így csak a tényleges kereséshez fordul a szolgáltatóhoz.
//
// Részei:
//   • Gazetteer – betöltés szövegből, keresés irányítószámra / névre, legközelebbi település
//   • GazetteerHolder – az app egészében elérhető példány (háttérszálon töltődik)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Település a táblából. */
data class Settlement(val name: String, val postcode: String, val at: LatLng)

class Gazetteer private constructor(
    private val byPostcode: Map<String, List<Settlement>>,
    private val byName: Map<String, Settlement>,
) {
    val size get() = byName.size

    /** Az irányítószámhoz tartozó település, ha egyértelmű (egy irányítószám több kis faluhoz is tartozhat). */
    fun townFor(postcode: String): Settlement? = byPostcode[postcode]?.let { l -> l.map { baseName(it.name) }.distinct().singleOrNull()?.let { n -> l.first().copy(name = n) } }

    /** Az irányítószámhoz tartozó összes település. */
    fun townsFor(postcode: String): List<Settlement> = byPostcode[postcode].orEmpty()

    /** A ponthoz legközelebbi település (középpontja szerint). */
    fun nearest(p: LatLng): Settlement? = byName.values.minByOrNull { distanceMeters(it.at, p) }

    /** Település-e a szó (ékezet- és kisbetű-függetlenül); ha igen, a középpontja. */
    fun town(name: String): Settlement? = byName[norm(name)]

    companion object {
        /** „Budapest V. kerület” → „Budapest”. */
        private fun baseName(n: String) = n.replace(Regex("\\s+[IVXL]+\\.\\s*kerület.*$", RegexOption.IGNORE_CASE), "").trim()

        /** Sorok: irányítószám TAB település TAB szélesség TAB hosszúság; # kezdetű sor megjegyzés. */
        fun parse(text: String): Gazetteer {
            val byPc = HashMap<String, MutableList<Settlement>>(4000); val byName = HashMap<String, Settlement>(4000)
            for (line in text.lineSequence()) {
                if (line.isBlank() || line.startsWith("#")) continue
                val f = line.split('\t'); if (f.size < 4) continue
                val s = Settlement(f[1].trim(), f[0].trim(), LatLng(f[2].toDoubleOrNull() ?: continue, f[3].toDoubleOrNull() ?: continue))
                byPc.getOrPut(s.postcode) { ArrayList(2) } += s
                byName.putIfAbsent(norm(s.name), s)
                byName.putIfAbsent(norm(baseName(s.name)), s.copy(name = baseName(s.name)))
            }
            return Gazetteer(byPc, byName)
        }
    }
}

/** Az app egészében használt tábla; null, amíg nem töltődött be (vagy a build nem tudta letölteni). */
object GazetteerHolder { @Volatile var data: Gazetteer? = null }
