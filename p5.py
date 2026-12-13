base='android/app/src/main/java/hu/ourplace/app/'
def sub(f,a,b):
    s=open(base+f).read(); assert s.count(a)==1,(f,a); open(base+f,'w').write(s.replace(a,b))

sub('location/Navigator.kt','if (prefs.value.navVoice) playPlop(scope)','if (prefs.value.navVoice) { playPlop(scope); scope.launch { delay(400); say("Kamera van az úton.") } }')

sub('domain/Nav.kt','j.put("use_tolls", tolls).put("use_highways", if (o.avoidHighways) 0.0 else 1.0)',
    'j.put("use_tolls", tolls).put("use_highways", if (o.avoidHighways) 0.0 else if (useDistance > 0) 0.5 else 1.0)')

sub('data/Routing.kt','val pick = pickBetter(base, routes.drop(1).filter { it.engine == "Valhalla" } + short) ?: return@withContext routes',
'''val pick = pickBetter(base, routes.drop(1).filter { it.engine == "Valhalla" } + short)
    if (pick == null) {
        // Nincs időben jobb: a lényegesen rövidebb (legfeljebb 15 %-kal lassabb) út választható alternatíva marad
        val alt = short.filter { alternates > 0 && base.lengthM - it.lengthM >= 3000 && it.timeS <= base.timeS * 1.15 }.minByOrNull { it.lengthM }
        return@withContext if (alt == null) routes else routes + alt.withEngine("Rövidebb")
    }''')

s=open(base+'domain/Training.kt').read()
s=s.replace('''// ───────── Másolható szövegek ─────────''','''// ───────── Saját mérés bármely úticélhoz ─────────
/** A terv becsült menetideje két, útvonal menti pont között (a manőverek idejéből arányosan). */
fun timeBetween(r: NavRoute, from: Double, to: Double): Double = r.maneuvers.sumOf { m ->
    val a = r.cum[m.begin.coerceIn(0, r.cum.size - 1)]; val b = r.cum[m.end.coerceIn(0, r.cum.size - 1)]
    if (b <= a) 0.0 else m.timeS * ((min(b, to) - max(a, from)).coerceAtLeast(0.0) / (b - a))
}

/** Korábban megmért szakasz, amely az új tervet is kiválthatja. `savedS`: ennyivel gyorsabb a mérés, mint a terv becslése. */
class Corridor(val path: List<LatLng>, val along: Double, val savedS: Double)

private const val CORRIDOR_END_M = 300.0
private const val CORRIDOR_TRIM_M = 1500.0

/**
 * A betanítások mint mért szakaszok, úticéltól függetlenül és mindkét irányban (visszafelé azonos menetidőt feltételezve).
 * Feltétel: a terv mindkét végpont közelében halad (ugyanazon a lábon), a köztes út viszont eltér. A legtöbbet hozó nyer.
 */
fun matchCorridor(all: List<TrainedRoute>, plan: NavRoute, vehicle: String): Corridor? = all
    .filter { it.vehicle == vehicle && it.driven.size >= 2 && it.drivenLengthM >= 5000 && it.drivenDurationS > 0 &&
        it.drivenLengthM / it.drivenDurationS in 6.0..42.0 }                     // hihetetlen átlagsebesség: hibás mérés
    .flatMap { t -> listOf(t.driven to t.drivenDurationS, t.driven.asReversed() to t.drivenDurationS) }
    .mapNotNull { (path, seconds) ->
        val a = locateOnRoute(plan, path.first(), null); val b = locateOnRoute(plan, path.last(), null)
        if (a.off > CORRIDOR_END_M || b.off > CORRIDOR_END_M || b.along - a.along < 5000) return@mapNotNull null
        if (plan.legEnds.any { plan.cum[it] > a.along && plan.cum[it] < b.along }) return@mapNotNull null
        if (locateOnRoute(plan, path[path.size / 2], null).off <= CORRIDOR_END_M) return@mapNotNull null
        // A végeken lévő csomóponti hurkokat levágjuk: visszafelé ezek nem járhatók
        val total = pathLengthM(path); var run = 0.0
        val inner = path.filterIndexed { i, p -> if (i > 0) run += distanceMeters(path[i - 1], p); run in CORRIDOR_TRIM_M..(total - CORRIDOR_TRIM_M) }
        if (inner.size < 2) null else Corridor(inner, a.along, timeBetween(plan, a.along, b.along) - seconds)
    }.maxByOrNull { it.savedS }

// ───────── Másolható szövegek ─────────''')
open(base+'domain/Training.kt','w').write(s)

f='location/Navigator.kt'
sub(f,'        if (ms.isEmpty()) return routes\n','        if (ms.isEmpty()) return applyCorridor(routes, me, st)\n')
sub(f,'    // ───────── Tervező ─────────\n','''    /** Más úticélhoz vagy ellenkező irányban mért szakasz: ha a mérés szerint gyorsabb, az a javasolt, különben alternatíva. */
    private suspend fun applyCorridor(routes: List<NavRoute>, me: LatLng, st: List<Waypoint>): List<NavRoute> {
        val o = options(); val base = routes.first()
        val c = matchCorridor(_trained.value, base, o.vehicle.key) ?: return routes
        if (c.savedS < -300) return routes                       // 5 percnél többel lassabb: nem érdemes felkínálni
        val leg = base.legEnds.indexOfFirst { base.cum[it] >= c.along - 1 }.coerceAtLeast(0)
        val group = ViaGroup(leg + 1, sampleVia(c.path, minOf(8, 19 - (1 + st.size))))
        if (group.pts.size < 2) return routes
        val tr = hu.ourplace.app.data.fetchTrainedRoute(listOf(me) + st.map { it.at }, o, listOf(group)) ?: return routes
        // Ha a tervező kerülővel (pl. visszafordulással) tudja csak bejárni, elvetjük
        if (tr.lengthM > base.lengthM + 2000) return routes
        val km = (base.lengthM - tr.lengthM) / 1000
        val min = Math.round(c.savedS / 60)
        return when {
            c.savedS >= 60 -> listOf(tr.withEngine("Mérted: kb. $min perccel gyorsabb")) + routes
            km >= 3 -> routes + tr.withEngine("Mérted: ${Math.round(km)} km-rel rövidebb")
            else -> routes
        }
    }

    // ───────── Tervező ─────────
''')
