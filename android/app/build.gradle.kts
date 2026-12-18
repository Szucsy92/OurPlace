// ══════════════════════════════════════════════════════════════════════
// build.gradle.kts (app) — az Android-alkalmazás buildje
// Részei: alapadatok és verzió (a CI adja), BuildConfig-mezők (kiadási tároló, Nostr-relék, TURN, TomTom-kulcs),
// kiadási aláírás (állandó kulcs), csomagolás, függőségek (Compose, MapLibre, WebRTC, OkHttp, CameraX, ZXing); csak arm64, tömörített natív könyvtárak.
// ══════════════════════════════════════════════════════════════════════

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "hu.ourplace.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "hu.ourplace.app"
        minSdk = 26
        targetSdk = 35
        // A CI adja: versionCode = futás sorszáma (+ eltolás), versionName = a workflow APP_VERSION értéke (pl. 3.6.9)
        versionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        // Csak 64 bites ARM (minden mai telefon): a WebRTC és a MapLibre natív könyvtárai ABI-nként ~10 MB-osak, a 4 ABI
        // együtt tette ~100 MB-ossá az APK-t. 32 bites vagy x86 eszközre így nem telepíthető.
        ndk { abiFilters += setOf("arm64-v8a") }
        versionName = System.getenv("APP_VERSION_NAME") ?: (project.findProperty("versionName") as String?) ?: "3.6.9"
        // Az OTA-frissítő ebből a GitHub-tárolóból keresi a legújabb kiadást
        buildConfigField("String", "RELEASE_REPOSITORY", "\"${System.getenv("GITHUB_REPOSITORY") ?: project.findProperty("releaseRepo") ?: ""}\"")
        // Jelzés: nyilvános Nostr-relék (cserélhető), opcionális TURN a nehéz hálózatokhoz
        buildConfigField("String", "NOSTR_RELAYS", "\"${System.getenv("NOSTR_RELAYS")?.takeIf { it.isNotBlank() } ?: project.findProperty("nostrRelays") ?: "wss://relay.damus.io,wss://nos.lol,wss://relay.primal.net"}\"")
        buildConfigField("String", "TURN_URLS", "\"${System.getenv("TURN_URLS")?.takeIf { it.isNotBlank() } ?: project.findProperty("turnUrls") ?: ""}\"")
        buildConfigField("String", "TURN_USERNAME", "\"${System.getenv("TURN_USERNAME")?.takeIf { it.isNotBlank() } ?: project.findProperty("turnUsername") ?: ""}\"")
        // Forgalmi infó: TomTom-kulcs – a TOMTOM_KEY GitHub-titok felülírja; enélkül a beépített (a beállításokban saját is megadható)
        buildConfigField("String", "TOMTOM_KEY", "\"${System.getenv("TOMTOM_KEY")?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9]+")) } ?: project.findProperty("tomtomKey") ?: "5cO0TlhXiZMyiVCuDS6NBxguPqDBkIUl"}\"")
        // Műholdkép: MapTiler-kulcs – a MAPTILER_KEY GitHub-titok felülírja; enélkül a beépített (vesszővel több jelölt is megadható: az első működő számít)
        buildConfigField("String", "MAPTILER_KEY", "\"${System.getenv("MAPTILER_KEY")?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9,]+")) } ?: project.findProperty("maptilerKey") ?: "YjccfH2sBlRz3dYzdocT"}\"")
        // Google-műholdkép: Google Maps Platform kulcs (Map Tiles API) – a GOOGLE_KEY GitHub-titok felülírja; enélkül a beépített
        buildConfigField("String", "GOOGLE_KEY", "\"${System.getenv("GOOGLE_KEY")?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) } ?: project.findProperty("googleKey") ?: "AIzaSyACOY2ZR0u0fY8KPXnuFIuGUQWCaRAxd8s"}\"")
        // Forgalmi infó tartalék: az Útinform (NAP) DATEX II letöltési címe (a feliratkozás azonosítójával); a NAP_URL titok felülírja
        buildConfigField("String", "NAP_URL", "\"${System.getenv("NAP_URL")?.trim()?.takeIf { it.startsWith("https://") } ?: "https://napphub.kozut.hu/hub-web//datex2/2_3/8b00e833-3e6e-4b5e-a295-54090ef5f16e/getDatex2Data"}\"")
        buildConfigField("String", "TURN_CREDENTIAL", "\"${System.getenv("TURN_CREDENTIAL")?.takeIf { it.isNotBlank() } ?: project.findProperty("turnCredential") ?: ""}\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    // Kiadási aláírás: a saját OurPlace-kulcs a signing ágról (a workflow tölti be; mindig ugyanaz, különben az OTA nem települ).
    // Kulcs nélkül a release build szándékosan elbukik – ideiglenes kulccsal aláírt APK-t soha nem készítünk.
    signingConfigs {
        create("release") {
            System.getenv("KS_FILE")?.let { f ->
                storeFile = file(f); storePassword = System.getenv("KS_PASSWORD")
                keyAlias = System.getenv("KS_ALIAS") ?: "ourplace"; keyPassword = System.getenv("KS_PASSWORD")
            }
        }
    }
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("release") } }
    packaging {
        resources.excludes += setOf("META-INF/versions/**", "META-INF/*.kotlin_module")
        // A natív könyvtárak tömörítve kerülnek az APK-ba (kisebb letöltés; telepítéskor kicsomagolódnak)
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui"); implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-process:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("org.maplibre.gl:android-sdk:11.5.2")
    implementation("io.getstream:stream-webrtc-android:1.3.8")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax"); implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax"); implementation("androidx.camera:camera-view:$camerax")

}
