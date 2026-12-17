// ══════════════════════════════════════════════════════════════════════════════
// JournalRecorder.kt — A saját napló rögzítése és tárolása
//
// A SharingEngine minden mérést ide is továbbad (követés közben és a ritka helyellenőrzéskor): a tartózkodás-követő állapota és
// a mért út a naplóba kerül (Journal.kt). A napló egy JSON-fájl a telefonon (háttérszálon töltve, késleltetve és atomikusan
// mentve). A helyek címkéje: település az offline jegyzékből; utcanév a Nominatimtól, csak ha a címek engedélyezve vannak.
//
// Részei:
//   • JournalRecorder – állapot, betöltés, mérés átvétele
//   • Mentés (késleltetett, atomikus)
//   • Címkék: település (offline), utcanév (beleegyezéssel, sorban)
//   • Törlés
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import android.content.Context
import hu.ourplace.app.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * A saját napló. [addressAllowed]: engedélyezve vannak-e a címek (utcanév-lekérés a naplóhoz is csak ekkor).
 * Csak a fő szálról hívandó (a SharingEngine onnan hívja).
 */
class JournalRecorder(ctx: Context, private val addressAllowed: () -> Boolean) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val file = File(ctx.filesDir, "journal.json")
    private val _data = MutableStateFlow(Journal(System.currentTimeMillis()))
    /** A napló (a felület ezt rajzolja). */
    val data: StateFlow<Journal> = _data.asStateFlow()
    /** Betöltődött-e már a fájl (addig a mérések közül csak az utolsó állapotot jegyezzük meg, és betöltés után vezetjük át). */
    private var ready = false
    private var pending: StayState? = null

    // ───────── Betöltés ─────────
    init {
        scope.launch {
            val now = System.currentTimeMillis()
            val loaded = withContext(Dispatchers.IO) { runCatching { if (file.exists()) parseJournal(file.readText()) else null }.getOrNull() }
            _data.value = (loaded ?: Journal(now)).pruned(now)
            ready = true
            pending?.let { observeState(it, null) }; pending = null
            resolveLabels(8)
        }
    }

    // ───────── Mérés átvétele ─────────
    /**
     * Egy mérés: [s] a tartózkodás-követő friss állapota, [gapFrom] az előző mérés ideje (adathiányhoz), [p] / [acc] a pont,
     * [mode] a közlekedési mód (null = ritka ellenőrzés, nem ismert).
     */
    fun observe(s: StayState, gapFrom: Long?, p: LatLng, acc: Double?, mode: TransportMode?, t: Long) {
        if (!ready) { pending = s; return }
        val before = _data.value
        val (a, changed) = syncJournal(before, s, gapFrom, ::townOf)
        val (b, closed) = journalFix(a, s, p, acc, mode, t, ::townOf)
        _data.value = b
        // Új tartózkodás: címke (utcanév) kérése; mentés szerkezeti változáskor, úton 5 percenként (a mért út ne vesszen el)
        if (b.stays.size > before.stays.size) resolveLabels(2)
        if (changed || closed || (b.trip != null && t - savedAt > 5 * 60_000L)) save()
    }

    /** Csak az állapot (betöltés után a várakozó). */
    private fun observeState(s: StayState, gapFrom: Long?) {
        val (a, changed) = syncJournal(_data.value, s, gapFrom, ::townOf)
        _data.value = a
        if (changed) save()
    }

    // ───────── Mentés ─────────
    private var savedAt = 0L
    private var saveJob: Job? = null
    /** Mentés 3 mp késleltetéssel (a sűrű változások egy írásba kerülnek), ideiglenes fájlba, majd átnevezéssel. */
    private fun save() {
        savedAt = System.currentTimeMillis()
        if (saveJob?.isActive == true) return
        saveJob = scope.launch {
            delay(3000)
            val text = _data.value.toJson()
            withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.writeText(text)
                    if (!tmp.renameTo(file)) { file.writeText(text); tmp.delete() }
                }
            }
        }
    }

    // ───────── Címkék ─────────
    /** Település a ponthoz (offline jegyzék; ha még nem töltődött be, később pótoljuk). */
    private fun townOf(p: LatLng): String? = GazetteerHolder.data?.nearest(p)?.name

    private var resolving = false
    /**
     * Hiányzó címkék pótlása: település az offline jegyzékből; utcanév a Nominatimtól (csak engedélyezett címeknél, mentett
     * helyen nem kell), legfeljebb [max] lekérés, sorban (a szolgáltató 1 kérés/mp-et enged). A napló megnyitásakor is fut.
     */
    fun resolveLabels(max: Int = 20) {
        if (!ready || resolving) return
        resolving = true
        scope.launch {
            try {
                var j = _data.value; var changed = false
                // Település: azonnal, hálózat nélkül
                if (GazetteerHolder.data != null && j.stays.any { it.town == null }) {
                    j = j.copy(stays = j.stays.map { if (it.town == null) it.copy(town = townOf(LatLng(it.lat, it.lng))) else it }); changed = true
                }
                if (changed) { _data.value = j; save() }
                if (!addressAllowed()) return@launch
                val todo = _data.value.stays.filter { it.road == null && it.name == null }.sortedByDescending { it.start }.take(max)
                for (st in todo) {
                    val info = try { lookupAddress(st.lat, st.lng, 30.0) } catch (e: NoAddress) { null } catch (e: CancellationException) { throw e } catch (e: Exception) { break }
                    val cur = _data.value
                    _data.value = cur.copy(stays = cur.stays.map { if (it.start == st.start) it.copy(road = info?.road ?: "", town = info?.town ?: it.town) else it })
                    save()
                }
            } finally { resolving = false }
        }
    }

    // ───────── Törlés ─────────
    /** A teljes napló törlése (a rögzítés innen újraindul). */
    fun clear() {
        saveJob?.cancel()
        _data.value = Journal(System.currentTimeMillis())
        scope.launch(Dispatchers.IO) { runCatching { file.delete() } }
    }
}
