// ══════════════════════════════════════════════════════════════════════════════
// PowerMode.kt — Energia-ütemezés
//
// Két üzemmód. PONTOS (valós idejű): ha a képernyő látható, ha navigálunk, vagy ha megosztás közben valaki épp nézi a
// helyzetünket (a társ appja előtérben van – „watch” jelzés). Mozgás közben 1 mp-es GPS, a küldés az előrejelzéssel szinkron;
// tartós állásnál látható appnál 3 mp, háttérben (néző mellett) a GPS szünetel, navigáció közben 1 mp marad.
// TAKARÉKOS: megosztás közben, ha senki sem néz: mozgásban 10 mp-es GPS (a lapka kötegelve küldi), küldés 10 mp-enként;
// tartós állásnál (a gyorsulásmérő szerint is mozdulatlan) a GPS teljesen leáll, a mozgásérzékelő ébreszt; a helyzet
// percenként „él még” jelzéssel megy. Megosztás és navigáció nélkül, háttérben nincs helymeghatározás.
//
// Részei:
//   • Állandók
//   • PowerContext / precise / desiredGpsIntervalMs / publishEveryMs
//   • Mélyalvás (deepSleepAllowed)
//   • movementWake
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

const val ACTIVE_GPS_MS = 1000L
const val STILL_GPS_MS = 3000L
const val IDLE_GPS_MS = 5000L
/** Takarékos mód, mozgásban. */
const val ECO_GPS_MS = 10_000L
/** Takarékos mód, tartósan állva: a GPS ki van kapcsolva (a mozgásérzékelő ébreszt). */
const val PAUSED_GPS_MS = Long.MAX_VALUE
const val CALM_AFTER_MS = 60_000L
const val MOVING_SPEED = 0.55
/**
 * Takarékos módban (senki sem néz) a műholdas pontok kötegelve érkeznek: a GPS-lapka gyűjti őket, a CPU közben alhat.
 * 25 mp: így a köteg legrégebbi pontja is 30 mp-en belüli (a régebbit a szűrő eldobná).
 */
const val ECO_BATCH_MS = 25_000L
/** A CPU alhat (nem pontos módban): ilyen időközönként egy rövid ébresztés frissíti a relékapcsolatokat. */
const val KEEPALIVE_MS = 4 * 60_000L
/** Lekérés: ennyi idő alatt kell a lekérőnek ténylegesen néznie (előtérben, bekapcsolt képernyővel); különben leáll. */
const val PULL_START_MS = 15_000L
/** Ennyi ideig számít „nézőnek” a társ az utolsó jelzése után. */
const val WATCH_TTL_MS = 20_000L

/**
 * @param watched megosztás közben valaki épp nézi a helyzetet (előtérben lévő társ-app)
 * @param calm tartósan áll (1 perce, a telefon fizikailag sem mozog, friss mozgásjel nélkül)
 */
data class PowerContext(val visible: Boolean, val sharing: Boolean, val watched: Boolean, val calm: Boolean, val navigating: Boolean = false)

/** Pontos (valós idejű) mód: látható képernyő, navigáció, vagy néző a megosztás alatt. */
fun precise(ctx: PowerContext) = ctx.visible || ctx.navigating || (ctx.sharing && ctx.watched)

/**
 * A GPS időköze. Mozgás közben pontos módban mindig 1 mp: így a fordulás / lassítás ~1 mp-en belül kiderül, és a fogadó
 * jelölője nem fut túl (a küldés ritkítását az előrejelzés végzi, DeadReckoning.kt). Tartós állásnál (1 perce áll, a telefon
 * fizikailag sem mozog, friss mozgásjel nincs):
 *  • navigáció: 1 mp marad (a manőver-bemondások pontossága);
 *  • látható app: 3 mp (a saját jelölő nem mozog; az első mozdulatra azonnal 1 mp);
 *  • néznek (háttérben): a GPS szünetel – a helyzet a mozdulatlanság alapján „friss” marad, az első mozdulatra 1 mp;
 *  • senki sem néz: szünet (takarékos mód), mozgásban 10 mp.
 */
fun desiredGpsIntervalMs(ctx: PowerContext): Long = when {
    ctx.navigating -> ACTIVE_GPS_MS
    ctx.visible -> if (ctx.calm) STILL_GPS_MS else ACTIVE_GPS_MS
    ctx.sharing && ctx.watched -> if (ctx.calm) PAUSED_GPS_MS else ACTIVE_GPS_MS
    ctx.sharing -> if (ctx.calm) PAUSED_GPS_MS else ECO_GPS_MS
    else -> IDLE_GPS_MS
}

// ───────── Mélyalvás ─────────
/** Ennyi szüneteltetett (álló) idő után engedjük el a CPU-t. */
const val DEEP_SLEEP_AFTER_MS = 10 * 60_000L
/** Mélyalvásban ilyen időközönként ébred egy KÖNNYŰ ellenőrzésre (csak a relén hallgatózik, nézi-e valaki a szobát). Az Android mélyalvásban (Doze) széthúzhatja. */
const val DEEP_SLEEP_PULSE_MS = 2 * 60_000L
/** Ha az utolsó nézés óta még nincs fél óra, sűrűbben ellenőriz (aki egyszer ránézett, hamar újra ránéz). */
const val DEEP_SLEEP_PULSE_RECENT_MS = 60_000L
const val DEEP_SLEEP_RECENT_WINDOW_MS = 30 * 60_000L
/** A könnyű ellenőrzés ablaka: a nézők 4 mp-enként (kapcsolattal 8 mp-enként) jeleznek („hi”), plusz a relékhez kapcsolódás ideje. */
const val DEEP_SLEEP_CHECK_MS = 9_000L
/** Mélyalvásban az ellenőrzések gyakorisága (ha nemrég néztek, sűrűbben). */
fun deepSleepPulseMs(sinceViewerMs: Long): Long = if (sinceViewerMs in 0..DEEP_SLEEP_RECENT_WINDOW_MS) DEEP_SLEEP_PULSE_RECENT_MS else DEEP_SLEEP_PULSE_MS
/** Ennyi ideig marad ébren, ha az ellenőrzés találatot hozott (a P2P-kapcsolat felépül, a helyzet kimegy). */
const val DEEP_SLEEP_PULSE_AWAKE_MS = 25_000L
const val LOW_BATTERY_PERCENT = 30

/**
 * Elengedhető-e a CPU (mélyalvás): csak takarékos, szüneteltetett GPS mellett, 10 perc állás után, és ha a kapcsoló be van
 * kapcsolva, vagy az akku legfeljebb 30% és nem töltődik.
 */
fun deepSleepAllowed(pausedForMs: Long, precise: Boolean, pref: Boolean, battery: Int?, charging: Boolean): Boolean =
    !precise && pausedForMs >= DEEP_SLEEP_AFTER_MS &&
        (pref || (battery != null && battery <= LOW_BATTERY_PERCENT && !charging))

/** Helyzetküldés gyakorisága: pontos módban 1–2 mp (állva 8: a nézőnél így is „friss”, 15 mp-en belüli marad), takarékosban 10 mp, állva percenként. */
fun publishEveryMs(precise: Boolean, visible: Boolean, still: Boolean): Long = when {
    precise -> if (still) STILL_PUBLISH_INTERVAL_MS else if (visible) PUBLISH_INTERVAL_MS else HIDDEN_PUBLISH_INTERVAL_MS
    still -> 60_000L
    else -> 10_000L
}

/** Ritkított mérésnél a nyers fixből észleli az indulást: ilyenkor azonnal vissza kell váltani 1 mp-re. */
fun movementWake(lat: Double, lng: Double, speed: Double?, acc: Double?, anchor: LatLng?): Boolean {
    if (speed != null && speed.isFinite() && speed >= MOVING_SPEED && (acc == null || acc <= 30)) return true
    if (anchor == null) return false
    val radius = (acc ?: 10.0).coerceIn(10.0, 40.0)
    return distanceMeters(anchor, LatLng(lat, lng)) > radius * 1.5
}
