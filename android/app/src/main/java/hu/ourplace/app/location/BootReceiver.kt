// ══════════════════════════════════════════════════════════════════════════════
// BootReceiver.kt — Folytatás újraindítás / frissítés után
//
// A telefon újraindulása vagy az app frissítése után a megosztás és a lekérhetőség (csillagozott társak) magától
// folytatódik, az app megnyitása nélkül. Maga a vevő semmit sem csinál: elindulásával felépül az AppGraph
// (OurPlaceApp.onCreate), ami a mentett állapotból folytatja a megosztást, és szükség esetén elindítja a szolgáltatást.
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Újraindítás / frissítés után elindítja az app folyamatát (a gráf a mentett állapotból folytat). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as? hu.ourplace.app.OurPlaceApp)?.graph
    }
}
