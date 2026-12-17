# Architektúra (OurPlace 3.5.7)

```
UI (Compose / SwiftUI)
   ↓ állapot: StateFlow / @Published
AppGraph / AppModel  (alkalmazás-szintű, nem az Activity/View élettartamához kötött)
   ├─ SharingEngine   nyers fix → DriftFilter → saját helyek → Wi-Fi-rögzítés → önkép + küldés (energia-ütemezéssel)
   ├─ PeerManager     szobák, üzenet-validálás, tagnévsor, nyomvonalak, aláírt gazdai műveletek
   ├─ TrackRecorder   útvonal-rögzítés (saját és mások)
   ├─ Store           SharedPreferences/UserDefaults (JSON); Keychain a privát kulcsnak (iOS)
   └─ PeerTransport   WebRtcTransport (adatcsatorna) + NostrSignaling (titkosított SDP-csere)
domain/  tiszta, platformfüggetlen logika (nincs benne Android-/iOS-API)
```

- **Android**: a `SharingEngine` az `Application`-ben él; a `SharingService` (előtér, `location` típus) csak a folyamatot tartja életben és az értesítést adja. Az indítást a megosztás-kapcsoló váltja ki (`AppGraph` figyeli az `engine.state.sharing`-et).
- **iOS**: `SharingEngine` + `LocationService` (`CLLocationManager`, háttérmód a megosztás alatt).
- **Életciklus**: előtér/háttér (`ProcessLifecycleOwner` / `scenePhase`) → `setVisible`, ami az energia-módot (pontos / takarékos, `PowerMode.kt`) és a küldési gyakoriságot vezérli; előtérbe lépéskor `peers.setWatching(true)` („nézem” jelzés a társaknak) és `peers.wake()` (újracsatlakozás + újraközlés).
- **Biztonsági határ**: minden bejövő P2P adat a `parse*` függvényeken megy át; a gazdai műveleteket a szoba `ownerKey`-ével ellenőrizzük. Helyzet csak azonosított, nem kizárt társnak megy.

## Fájltérkép – Android (`android/app/src/main/java/hu/ourplace/app/`)

| Fájl | Mire való |
|---|---|
| `OurPlaceApp.kt` | Application + AppGraph: az app-szintű objektumok összekötése, OTA, szobaműveletek |
| **data/** | |
| `Store.kt` | Helyi tárolás (profil, szobák, névsorok, helyek, útvonalak, kizárások) |
| `Updater.kt` | OTA: legújabb kiadás, APK letöltése és telepítése (Android 12+: csendben is); közös `USER_AGENT` |
| `BackgroundUpdate.kt` | Háttérfrissítés: ütemezés (6 óránként / bezárás után), a feladat, a csendes telepítés eredménye |
| `Address.kt` | Címkeresés Nominatimon (beleegyezés után, gyorsítótárral) |
| `Route.kt` | Gyalogút OSRM-en (csak kérésre) |
| `Routing.kt` | Útvonaltervezés (Valhalla: autó, teherautó, gyalog, kerékpár, fizetős utak, alternatívák) és helykeresés (Photon) |
| `OfflineMap.kt` | Offline térkép előtöltése Wi-Fin |
| `TrackRecorder.kt` | Útvonal-rögzítés és mentés |
| `MeasureRecorder.kt` | Mérés rögzítése a szűrő hangolásához, anonimizált megosztás |
| **domain/** | |
| `DriftFilter.kt` | A saját pont simítása: horgony állva, Kalman mozgásban |
| `Places.kt` | Saját helyek: GPS-eltérés tanulása és korrekció |
| `WifiPlaces.kt` | Saját helyek Wi-Fi-felismerése (bent a pont a helyén marad) |
| `MeasureLog.kt` | Mérésnapló formátuma, anonimizálás |
| `PeerMessages.kt` | P2P üzenettípusok és ellenőrzésük |
| `Coords.kt` | Koordináta, fok-perc-másodperc, geo:, Google Maps- és Waze-link felismerése (Waze geohash is) |
| `Favorites.kt` | Kedvenc helyek (otthon, munkahely, parkoló, csillag), úticél-előzmények, gyakori hely ajánlása |
| `Nav.kt` | Navigáció tiszta logikája: Valhalla kérés/válasz, polyline, illesztés az útvonalra, haladás, szövegek |
| `Training.kt` (domain) | Betanított útvonalak tiszta logikája: bejegyzés (úticél + eredeti tervezett + betanított út), tárolás, átmenő pontok mintavétele, illesztés az új tervhez, másolható JSON |
| `Rooms.kt` / `Moderation.kt` | Szobakód, meghívó; aláírt gazdai műveletek |
| `Roster.kt` | Tagnévsor, profilképek |
| `Freshness.kt` / `Tracking.kt` / `PowerMode.kt` | Frissesség, nyomvonal és küldési ütem, GPS-gyakoriság |
| `Transport.kt` / `Heading.kt` / `Sensors.kt` / `Motion.kt` | Közlekedési mód, irány, járás, mozdulatlanság, környezet-változás |
| `Recording.kt` / `Route.kt` | Rögzített útvonal számításai; „Találjanak el hozzám” út |
| `MapMath.kt` / `PersonColors.kt` / `Update.kt` | Geometria; személyszínek; OTA kiadás-választás |
| **location/** | |
| `SharingEngine.kt` | A saját helyzet teljes folyamata |
| `Navigator.kt` | Tervező állapota és az aktív navigáció: bemondás, megérkezés, újratervezés, a társaknak küldött úticél |
| `LocationSource.kt` | Fixek (Fused vagy platform-szolgáltató) |
| `DeviceSensors.kt` / `EnvironmentSignals.kt` | Érzékelők; hálózat, Wi-Fi, cella, Bluetooth |
| `SharingService.kt` | Előtér-szolgáltatás a megosztás alatt |
| **p2p/** | |
| `PeerManager.kt` | Szobák, társak, bejövő/kimenő üzenetek |
| `WebRtcTransport.kt` / `NostrSignaling.kt` | Adatcsatorna; jelzés Nostr-reléken (relénként egy közös kapcsolat: `RelayPool`); tartalék út a reléken, ha nincs közvetlen kapcsolat; háttérben ritkuló jelentkezés |
| `RoomCrypto.kt` / `Schnorr.kt` / `PeerTransport.kt` | Jelzés-titkosítás; Nostr-aláírás; interfészek |
| **ui/** | |
| `MainActivity.kt` | Engedélyek, meghívó-linkek, láthatóság |
| `MapScreen.kt` / `MapScreenParts.kt` | Főképernyő és elemei |
| `LiveMap.kt` / `MapMarker.kt` | Térkép, jelölők, kamera |
| `Panels.kt` | Ablakok: profil, engedélyek, szobák, beállítások, saját helyek |
| `Design.kt` / `Palette.kt` | Design-rendszer; színek és színtémák (ThemeId) |
| `Brand.kt` | Márkanév és jel a fejlécben (dupla koppintás = színtéma) |
| `RoutePlanner.kt` | Útvonaltervező lap (keresés, megállók húzással, jármű, fizetős utak, változatok), navigációs sávok, Navigáció / Térkép forrás beállítás |
| `Training.kt` (ui) | „Útvonal betanítása” gomb a térkép jobb alsó sarkában és a Beállítások → Betanított útvonalak nézet (másolás: teljes / csak a szakasz) |
| `RecUi.kt` / `Tracks.kt` / `MeasureUi.kt` | Útvonal-rögzítés, kapszulamenü, mérés |
| `Qr.kt` / `RoundedQr.kt` / `Avatar.kt` / `Perms.kt` | QR-olvasó és -rajz, profilkép, engedélyállapot |

## Fájltérkép – iOS (`ios/OurPlace/`)

| Fájl | Mire való |
|---|---|
| `UI/App.swift` / `UI/AppModel.swift` | Belépési pont; app-szintű állapot (AppGraph megfelelője) |
| `UI/MapScreen.swift` / `UI/LiveMap.swift` / `UI/Panels.swift` | Főképernyő, térkép, ablakok |
| `UI/Design.swift` / `UI/Palette.swift` / `UI/Qr.swift` | Design-rendszer, színek, QR |
| `Location/SharingEngine.swift` / `Location/LocationService.swift` | Helyzetmotor; CLLocationManager és érzékelők |
| `P2P/PeerManager.swift` / `P2P/Transport.swift` / `P2P/WebRtcTransport.swift` | Szobák és társak; jelzés; adatcsatorna |
| `Domain/*.swift` | Az Android `domain/` megfelelői (szűrő, üzenetek, szobák, névsor, helyek) |
| `Data/Store.swift` | Helyi tárolás, Keychain, címkeresés |

Az iOS-változatban még nincs: „Találjanak el hozzám”, útvonal-rögzítés, gyalogút, offline térkép, mérés, Wi-Fi-felismerés, OTA (a platform nem engedi).

## Build és kiadás
`.github/workflows/app-build.yml`: minden `main`-re érkező commit után egyetlen aláírt APK (`ourplace-<verzió>-<dátum>.apk`, kulcs a `signing` ágon), majd GitHub-kiadás; IPA nem készül. A verzió a workflow `APP_VERSION` értéke; az app a kiadás címkéjének végéről (versionCode) ismeri fel a frissítést.
