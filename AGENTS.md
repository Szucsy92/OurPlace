# Fejlesztési irányelvek (Android + iOS)

- A repó csak natív kódot tartalmaz: `android/` (Kotlin, Jetpack Compose) és `ios/` (SwiftUI, XcodeGen). Nincs WebView, Node vagy Capacitor; webes kódot ne vezess vissza.
- Nincs fiók és nincs központi tárolás: a profil helyi, a helyzet közvetlenül telefonról telefonra megy WebRTC adatcsatornán. A jelzés (SDP-csere) nyilvános Nostr-reléken át, AES-256-GCM-mel titkosítva történik. Saját szervert ne vezess be.
- A szobakód egyszerre a szoba azonosítója és a titkosítás jelszava. Csak a gazda megosztó/QR panelén keresztül hagyja el a telefont, a linkekben a `#` után áll.
- A saját nyomkövetés memóriában marad; csak a megosztás-kapcsoló küldhet koordinátát. Kikapcsoláskor `null` helyzet megy, hogy a társak elrejtsék a jelölőt.
- Minden bejövő P2P üzenet a `PeerMessages.kt` / `Messages.swift` `parse*` függvényein megy át, mielőtt az állapotba kerül: bármelyik szobatag küldhet tetszőleges adatot.
- Helyzetet, megosztáskérést és „Találjanak el” jelzést **csak azonosított (hello-t küldött), nem kizárt** társnak küldj (`viewers()` / `sendToViewers()`). Cél nélküli `send` minden nyitott csatornára menne, a kizárt félre is. Kizáráskor a kapcsolatot `disconnect`-tel bontani kell.
- A gazdai műveletek (`close`, `kick`) ECDSA P-256 aláírásúak; a tagok a meghívóban kapott `ownerKey`-jel ellenőrzik. Régi, kulcs nélküli szoba csak helyben törölhető.
- A tiszta logika (`domain/`) platformfüggetlen (nincs benne Android-API); az Android és iOS port viselkedése legyen azonos (`DriftFilter`, `Transport`, `Freshness`, `Roster` stb.).
- Az eredeti GPS-mérési időbélyeget őrizd meg újraközléskor és szívverésnél; elavult koordináta ne tűnjön frissnek.
- Harmadik félhez (Nominatim cím, OSRM gyalogút) csak kifejezett felhasználói beleegyezéssel/kéréssel kerülhet koordináta.
- Az APK a GitHub Actions workflow-val készül (minden main-re érkező commit után, vagy kézzel) (`.github/workflows/app-build.yml`). Az APK a saját OurPlace-kulccsal van aláírva, amely titkosítva a `signing` ágon van (alias `ourplace`; jelszó: `ANDROID_KEYSTORE_PASSWORD` secret vagy a `signing` ágon a `keystore.pass`); az első futás egyszer generálja. A `signing` ágat ne töröld, és a kulcsot ne tedd a main ágra. IPA nem készül (az iOS-kód kézzel építhető).
- Betűk és Lucide-ikonok a `scripts/fetch-assets.py`-jal töltődnek le build előtt; nem részei a repónak.
- Kerüld az új Google-függőséget. Jelenleg csak a `play-services-location` (Fused helyzet + helybeállítás-párbeszéd) maradt, Play-szolgáltatások nélkül a platform szolgáltatójára vált.
- A mérésnapló formátuma a `domain/MeasureLog.kt` fejlécében van.
- A Wi-Fi-felismerés (`domain/WifiPlaces.kt`) csak a megjelenített pontot rögzíti, a drift-szűrő állapotát nem módosítja.
- Verzió: a `.github/workflows/app-build.yml` `APP_VERSION` értéke (jelenleg 3.6.7). Új verzióhoz csak ezt írd át. Szabály: minden módosítás új verzió – a 3.5.0 után 3.5.1 … 3.6.7, majd 3.6.7 (az utolsó jegy 0–9, utána a középső ugrik). Verzióemeléskor a függőségek verziószámaihoz (pl. `com.google.zxing:core:3.5.3`) ne nyúlj – vakon cserélve nem létező könyvtárverzió lesz belőle.
- Minden forrásfájl elején fejléc áll (mire való, milyen részekből áll), a nagyobb fájlokban `// ───────── … ─────────` szakaszjelölők. Új fájlnál és új résznél ezt kövesd.
- A betanított útvonalak (`Training.kt`) csak a telefonon tárolódnak (Store `trained`), a társaknak nem mennek ki; a tervezéshez a koordináták a szokásos tervezőnek (Valhalla) kerülnek, mint bármely útvonaltervezésnél.
