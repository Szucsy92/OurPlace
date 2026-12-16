// ══════════════════════════════════════════════════════════════════════════════
// Perms.kt — Engedélyek lekérdezése
//
// Engedélyállapotok egy helyen és az Activity által adott engedélykérő műveletek.
//
// Részei:
//   • Perms
//   • PermissionActions
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** Engedély-ellenőrzések és a rendszerbeállítások megnyitása. */
object Perms {
    /** Megvan-e az engedély. */
    private fun has(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
    /** Pontos hely. */
    fun fine(c: Context) = has(c, Manifest.permission.ACCESS_FINE_LOCATION)
    /** Bármilyen (pontos vagy hozzávetőleges) hely. */
    fun anyLocation(c: Context) = fine(c) || has(c, Manifest.permission.ACCESS_COARSE_LOCATION)
    /** Háttérbeli hely („Mindig”). */
    fun background(c: Context) = Build.VERSION.SDK_INT < 29 || has(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    /** Értesítések (engedély és bekapcsolt állapot). */
    fun notifications(c: Context) = (Build.VERSION.SDK_INT < 33 || has(c, Manifest.permission.POST_NOTIFICATIONS)) && NotificationManagerCompat.from(c).areNotificationsEnabled()
    /** Kamera (QR-kód olvasás). */
    fun camera(c: Context) = has(c, Manifest.permission.CAMERA)
    /** Lépésérzékelő: Android 10+ futásidejű engedély; régebbin nincs rá szükség. */
    fun motion(c: Context) = Build.VERSION.SDK_INT < 29 || has(c, Manifest.permission.ACTIVITY_RECOGNITION)
    /** Közeli eszközök (Bluetooth LE): Android 12+: BLUETOOTH_SCAN; régebbin a helyengedély elég. */
    fun nearby(c: Context) = if (Build.VERSION.SDK_INT >= 31) has(c, Manifest.permission.BLUETOOTH_SCAN) else anyLocation(c)
    /** Az app rendszerbeállításainak megnyitása. */
    fun openSettings(c: Context) = c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    /** Akkumulátor-optimalizálás beállításainak megnyitása. */
    fun openBatterySettings(c: Context) = c.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Az Activity által adott engedélykérő műveletek. */
class PermissionActions(val requestLocation: () -> Unit, val requestBackground: () -> Unit, val requestNotifications: () -> Unit, val requestCamera: (() -> Unit) -> Unit,
    val requestMotion: () -> Unit = {}, val requestNearby: () -> Unit = {})
