// ══════════════════════════════════════════════════════════════════════════════
// Updater.kt — OTA-frissítő
//
// A legújabb kiadás lekérése a GitHub Releases-ből, az APK letöltése folyamatjelzéssel, telepítése: Android 12-től
// a háttérben, megerősítés nélkül (csendes frissítés), egyébként a rendszer telepítőjével.
//
// Részei:
//   • USER_AGENT – az app azonosítója minden HTTP-kérésben
//   • Telepített verzió (versionCode / versionName)
//   • latest() – legújabb kiadás
//   • download() / downloaded() / install() / cleanup() – a csomag megmarad, amíg telepítésre nem kerül
//   • Csendes frissítés – silentPossible / installSilently / markBlocked / noteFailure / updatedNotice
//   • openInBrowser() – tartalék letöltés böngészőben
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import hu.ourplace.app.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** A telepítés eredménye: elindult / engedély kell / sikertelen. */
enum class InstallState { INSTALLING, NEEDS_PERMISSION, FAILED }

/** A HTTP-kérések azonosítója (GitHub, Nominatim, OSRM): az app neve és verziója. */
val USER_AGENT = "OurPlace/${hu.ourplace.app.BuildConfig.VERSION_NAME} (Android)"

/** OTA-frissítő: legújabb kiadás a GitHubról (saját szerver nélkül), letöltés, telepítés a rendszer telepítőjével. */
class Updater(private val ctx: Context) {
    /** A telepített verziószám (build). */
    fun installedVersionCode(): Long = runCatching {
        val i = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()
    }.getOrDefault(0L)

    /** A telepített verzió neve (pl. 4.2.0). */
    fun installedVersionName(): String = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")

    /** Hiba esetén kivételt dob (a hívó dönti el, jelezze-e). */
    suspend fun latest(repo: String): AppRelease? = withContext(Dispatchers.IO) {
        if (!validRepository(repo)) return@withContext null
        val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json"); c.setRequestProperty("User-Agent", USER_AGENT)
        // Feltételes kérés: ha nincs új kiadás, a GitHub 304-et ad, ami nem számít bele az óránkénti 60-as korlátba
        // (két telefon egy Wi-Fin, gyakori előtérbe vétel mellett is mindig működik az ellenőrzés)
        if (etagRepo == repo) etag?.let { c.setRequestProperty("If-None-Match", it) }
        c.useCaches = false; c.connectTimeout = 10_000; c.readTimeout = 10_000
        try {
            when (c.responseCode) {
                304 -> cachedRelease
                200 -> pickRelease(JSONObject(c.inputStream.bufferedReader().readText())).also {
                    etag = c.getHeaderField("ETag"); etagRepo = repo; cachedRelease = it
                }
                else -> throw java.io.IOException("status ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }
    @Volatile private var etag: String? = null
    @Volatile private var etagRepo: String? = null
    @Volatile private var cachedRelease: AppRelease? = null

    // ───────── A letöltött csomag megmarad, amíg telepítésre nem kerül ─────────
    // Nem a gyorsítótárban van (azt a rendszer bármikor ürítheti): filesDir/updates. Csak a már telepített (vagy régebbi)
    // verzió csomagját töröljük – így ha a telepítés megszakad vagy „Később”-t választasz, a csomag megmarad.
    private val updDir: File get() = File(ctx.filesDir, "updates").apply { mkdirs() }
    /** A letöltött csomag fájlja egy verzióhoz. */
    private fun apkFile(code: Long) = File(updDir, "ourplace-$code.apk")

    /** Az APK-ban lévő verziószám (ha a mi csomagunk) – így csak ép, a várt verziójú fájl kerül a telepítőhöz. */
    private fun archiveCode(f: File): Long? = runCatching {
        val pi = ctx.packageManager.getPackageArchiveInfo(f.path, 0) ?: return null
        if (pi.packageName != ctx.packageName) null
        else if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrNull()

    /** A már letöltött, ellenőrzött csomag ehhez a verzióhoz, vagy null. */
    fun downloaded(code: Long): File? = apkFile(code).takeIf { it.length() > 1_000_000 && archiveCode(it) == code }

    /** A már telepített (vagy régebbi) verziók csomagjainak törlése; a régi (gyorsítótáras) hely kiürítése. */
    fun cleanup(installed: Long) {
        File(ctx.cacheDir, "updates").deleteRecursively()
        updDir.listFiles()?.forEach { f ->
            val c = Regex("ourplace-(\\d+)\\.apk(\\.part)?").find(f.name)?.groupValues?.get(1)?.toLongOrNull()
            if (c == null || c <= installed) f.delete()
        }
    }

    /**
     * Letöltés (a megszakadt letöltés folytatódik), majd ellenőrzés: a csomagban a várt verziószám van. A fájl megmarad –
     * ha most nem telepíted, a következő megnyitáskor újra letöltés nélkül felajánljuk.
     */
    suspend fun download(url: String, code: Long, onProgress: (Int?) -> Unit): File? = withContext(Dispatchers.IO) {
        if (!validApkUrl(url)) return@withContext null
        downloaded(code)?.let { return@withContext it }
        runCatching {
            val target = apkFile(code); val part = File(target.path + ".part")
            val have = part.length()
            val c = URL(url).openConnection() as HttpURLConnection
            c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 15_000; c.readTimeout = 30_000
            if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
            val status = c.responseCode
            if (status == 416) { part.delete(); c.disconnect(); error("újrakezdés") }
            if (status != 200 && status != 206) { c.disconnect(); error("status $status") }
            val resume = status == 206
            val total = (if (resume) have else 0L) + c.contentLengthLong.coerceAtLeast(0)
            var done = if (resume) have else 0L; var lastPct = -1
            c.inputStream.use { inp -> java.io.FileOutputStream(part, resume).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else null
                    if (pct != lastPct) { lastPct = pct ?: -1; onProgress(pct) }
                }
            } }
            c.disconnect()
            if (!part.renameTo(target)) error("nem menthető")
            if (archiveCode(target) != code) { target.delete(); error("hibás csomag") }   // hibaoldal vagy csonka fájl ne jusson a telepítőhöz
            updDir.listFiles()?.filter { it != target && !it.name.endsWith(".part") }?.forEach { it.delete() }
            target
        }.getOrNull()
    }

    /** A letöltött csomag átadása a rendszer telepítőjének (ha kell, előbb az engedély beállítása nyílik meg). A fájl megmarad. */
    fun install(apk: File): InstallState {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            // Ismeretlen forrásból való telepítés engedélyezése: a rendszer beállításai nyílnak meg, utána újra a Telepítésre kell koppintani
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return InstallState.NEEDS_PERMISSION
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", apk)
            ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            InstallState.INSTALLING
        }.getOrDefault(InstallState.FAILED)
    }

    // ───────── Csendes frissítés (Android 12+, megerősítő ablak nélkül) ─────────
    // Az app saját magát frissítheti a háttérben, ha van telepítési engedélye (ismeretlen forrás) és kéri az
    // UPDATE_PACKAGES_WITHOUT_USER_ACTION engedélyt (normál szintű, nem kell jóváhagyni). Ha a rendszer mégis megerősítést
    // kérne (vagy többször elbukik), arra a verzióra visszaállunk a szokásos frissítési ablakra.
    private val sp get() = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE)

    /** Mehet-e ez a verzió csendben: Android 12+, van telepítési engedély, a rendszer nem kért rá megerősítést, és háromszor sem bukott el. */
    fun silentPossible(code: Long): Boolean = Build.VERSION.SDK_INT >= 31 && ctx.packageManager.canRequestPackageInstalls() &&
        sp.getLong("blocked", 0L) != code && sp.getInt("fails_$code", 0) < 3

    /** A rendszer erre a verzióra megerősítést kért: ennél a verziónál a szokásos ablak jön. */
    fun markBlocked(code: Long) { sp.edit().putLong("blocked", code).apply() }

    /** Sikertelen csendes telepítés számlálása (3 után a szokásos ablak jön). */
    fun noteFailure(code: Long) { sp.edit().putInt("fails_$code", sp.getInt("fails_$code", 0) + 1).apply() }

    /** Először előtérben ez a verzió: ha közben (a háttérben) frissült, a verziónév egyszer – különben null. */
    fun updatedNotice(): String? {
        val now = installedVersionCode(); val last = sp.getLong("lastRun", 0L)
        if (last == now) return null
        sp.edit().putLong("lastRun", now).apply()
        return if (last in 1 until now) installedVersionName() else null
    }

    /** Egyszer szóljunk-e egy új verzióról (a háttérben települ) – verziónként csak az első alkalommal igaz. */
    fun firstAnnounce(code: Long): Boolean {
        if (sp.getLong("announced", 0L) == code) return false
        sp.edit().putLong("announced", code).apply(); return true
    }

    /**
     * Csendes telepítés PackageInstaller-munkamenettel, megerősítés nélkül. Az eredmény az [UpdateResultReceiver]-be érkezik;
     * sikernél a rendszer leállítja a folyamatot, és a frissítés után (MY_PACKAGE_REPLACED) a BootReceiver indítja újra.
     * @return elindult-e (a munkamenet átadva a rendszernek)
     */
    @androidx.annotation.RequiresApi(31)
    fun installSilently(apk: File, code: Long): Boolean = runCatching {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { s ->
                s.openWrite("base.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
                val i = Intent(ctx, UpdateResultReceiver::class.java).setAction(UpdateResultReceiver.ACTION).putExtra(UpdateResultReceiver.EXTRA_CODE, code)
                val p = PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                s.commit(p.intentSender)
            }
        } catch (e: Exception) { runCatching { pi.abandonSession(id) }; throw e }
        true
    }.getOrDefault(false)

    /** Félbehagyott (megerősítésre váró) munkamenet eldobása. */
    fun abandon(sessionId: Int) { if (sessionId >= 0) runCatching { ctx.packageManager.packageInstaller.abandonSession(sessionId) } }

    /** Tartalék: a böngésző veszi át a letöltést. */
    fun openInBrowser(url: String) = ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
