// ══════════════════════════════════════════════════════════════════════════════
// Update.kt — OTA: kiadás kiválasztása
//
// A GitHub kiadásból a letölthető APK és a build-szám kiolvasása, szigorú URL-ellenőrzéssel.
//
// Részei:
//   • AppRelease
//   • validRepository / validApkUrl / needsUpdate
//   • buildFromTag / pickRelease
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import org.json.JSONObject
import java.net.URI

/** OTA: a kiadások helye a GitHub Releases; a címke a futás sorszámával végződik (v3.5.7-2026-12-09_1530-42): ez a versionCode. */
data class AppRelease(val versionCode: Long, val version: String, val apk: String)

private val REPO_RE = Regex("^[\\w.-]{1,100}/[\\w.-]{1,100}$")
private val APK_PATH = Regex("/releases/download/[^/]+/[\\w.-]+\\.apk$")

/** Érvényes „tulajdonos/repó” név-e. */
fun validRepository(r: String?) = r != null && REPO_RE.matches(r)
/** Újabb-e a kiadás. */
fun needsUpdate(installed: Long, latest: Long) = latest > installed

/** Megbízható APK-letöltési cím-e (GitHub). */
fun validApkUrl(v: String?): Boolean = runCatching {
    val u = URI(v ?: return false)
    u.scheme == "https" && u.host == "github.com" && APK_PATH.containsMatchIn(u.path)
}.getOrDefault(false)

/** „v3.5.7-2026-12-11_0930-42” → „3.5.7”. */
fun versionFromTag(tag: String): String? = Regex("^v?(\\d+\\.\\d+(\\.\\d+)?)").find(tag)?.groupValues?.get(1)

/** Build-szám a kiadás címkéjéből. */
fun buildFromTag(tag: String): Long? = Regex("-(\\d+)$").find(tag)?.groupValues?.get(1)?.toLongOrNull()

/** A kiadásból a letölthető APK és a build száma; null, ha nincs APK vagy nem olvasható a címke. */
fun pickRelease(data: JSONObject): AppRelease? {
    val build = buildFromTag(data.optString("tag_name")) ?: return null
    val assets = data.optJSONArray("assets") ?: return null
    val list = (0 until assets.length()).map { assets.getJSONObject(it) }
    val apk = list.firstOrNull { it.optString("name").endsWith(".apk") } ?: return null
    val url = apk.optString("browser_download_url")
    if (!validApkUrl(url)) return null
    // A verziószám a címkéből (v3.5.7-<dátum>-<build>), tartalékként a kiadás címéből („OurPlace 3.5.7 (#42)”)
    val ver = versionFromTag(data.optString("tag_name"))
        ?: Regex("\\d+\\.\\d+(\\.\\d+)?").find(data.optString("name"))?.value ?: ""
    return AppRelease(build, ver, url)
}
