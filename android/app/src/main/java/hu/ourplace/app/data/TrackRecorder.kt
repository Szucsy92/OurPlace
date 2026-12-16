// ══════════════════════════════════════════════════════════════════════════════
// TrackRecorder.kt — Útvonal-rögzítő
//
// Bármely személy (saját vagy szobatárs) pontjainak gyűjtése az indítástól a leállításig; 30 mp-enként fájlba
// ment, újraindítás után visszaállít.
//
// Részei:
//   • Állapot: összes útvonal, térképen látszók
//   • recover() – félbemaradt rögzítések lezárása
//   • feed() – új pont hozzáadása
//   • start / stop / save / discard / show / hide
//   • Mentés fájlba (persist, flush)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.*
import hu.ourplace.app.p2p.PeerState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.security.SecureRandom

/**
 * Útvonal-rögzítés: bármely személy (én vagy egy szobatárs) pozícióit gyűjti az indítástól a leállításig.
 * A saját pontokat a SharingEngine nyomvonalából, a másokét a P2P állapotból veszi; nincs külön helyadat-forrás és semmi sem hagyja el a telefont.
 * Az aktív rögzítéseket 30 mp-enként fájlba is menti, hogy egy folyamat-újraindítás ne vigye el őket.
 */
class TrackRecorder(
    private val store: Store, private val scope: CoroutineScope,
    selfTrack: StateFlow<List<TrackPoint>>, peerState: StateFlow<PeerState>, private val selfId: String,
) {
    private val _all = MutableStateFlow(recover(store.loadRecordings()))
    val all: StateFlow<List<Recording>> = _all.asStateFlow()
    /** A térképen látszó útvonalak azonosítói (az aktívak és a lezárt, még el nem döntöttek, valamint a listából megmutatottak). */
    private val _shown = MutableStateFlow<Set<String>>(emptySet())
    val shown: StateFlow<Set<String>> = _shown.asStateFlow()
    private val dirty = HashSet<String>()

    init {
        scope.launch { selfTrack.collect { pts -> pts.lastOrNull()?.let { feed(selfId, it) } } }
        scope.launch { peerState.collect { s -> for ((id, p) in s.people) p.points.lastOrNull()?.let { feed(id, it) } } }
        scope.launch { while (true) { delay(30_000); flush() } }
    }

    /** Újraindítás után a félbemaradt rögzítések lezárt, mentett útvonalként térnek vissza (az utolsó ismert pontig). */
    private fun recover(list: List<Recording>) = list.map { r ->
        if (r.active || !r.saved) r.finish(r.points.lastOrNull()?.t ?: r.startedAt).copy(saved = true).also { store.saveRecording(it) } else r
    }

    /** Új pont egy személy futó rögzítéséhez. */
    private fun feed(personId: String, pt: TrackPoint) {
        _all.update { list ->
            var changed = false
            val next = list.map { r ->
                if (r.active && r.personId == personId) { val n = r.withPoint(pt); if (n !== r) { changed = true; dirty.add(r.id) }; n } else r
            }
            if (changed) next else list
        }
    }

    /** A személy futó rögzítése (ha van). */
    fun activeFor(personId: String): Recording? = _all.value.firstOrNull { it.active && it.personId == personId }
    /** Rögzítés azonosító szerint. */
    fun get(id: String): Recording? = _all.value.firstOrNull { it.id == id }

    /** Rögzítés indítása egy személyről. */
    fun start(personId: String, name: String, avatar: String?, color: String, current: TrackPoint?, now: Long = System.currentTimeMillis()): String {
        activeFor(personId)?.let { return it.id }
        val id = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val r = Recording(id, personId, name, avatar, color, now, null, listOfNotNull(current))
        _all.update { it + r }; _shown.update { it + id }; dirty.add(id)
        return id
    }

    /** Rögzítés leállítása. */
    fun stop(id: String, now: Long = System.currentTimeMillis()) {
        _all.update { l -> l.map { if (it.id == id) it.finish(now) else it } }
        persist(id)
    }

    /** Rögzítés mentése (megmarad). */
    fun save(id: String) {
        _all.update { l -> l.map { if (it.id == id) it.copy(saved = true) else it } }
        persist(id)
        // Korlát: a legrégebbi mentett, éppen nem látszó útvonalak törlődnek
        val extra = _all.value.filter { it.saved && !it.active && it.id !in _shown.value }.sortedBy { it.startedAt }.take(maxOf(0, _all.value.count { it.saved } - MAX_SAVED_RECORDINGS))
        for (e in extra) discard(e.id)
    }

    /** Rögzítés eldobása. */
    fun discard(id: String) {
        _all.update { l -> l.filter { it.id != id } }; _shown.update { it - id }; dirty.remove(id)
        scope.launch(Dispatchers.IO) { store.deleteRecording(id) }
    }

    /** Rögzítés megjelenítése a térképen. */
    fun show(id: String) = _shown.update { it + id }
    /** Rögzítés elrejtése. */
    fun hide(id: String) = _shown.update { it - id }

    /** Rögzítés fájlba írása. */
    private fun persist(id: String) {
        dirty.remove(id)
        val r = get(id) ?: return
        scope.launch(Dispatchers.IO) { store.saveRecording(r) }
    }
    /** A futó rögzítések időszakos mentése. */
    private suspend fun flush() {
        val ids = dirty.toList(); dirty.clear()
        val recs = _all.value.filter { it.id in ids }
        if (recs.isNotEmpty()) withContext(Dispatchers.IO) { recs.forEach { store.saveRecording(it) } }
    }
}
