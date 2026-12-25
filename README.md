# OurPlace 3.6.9

Szerver nélküli, végponttól végpontig titkosított helymegosztás: **Android** (Kotlin, Jetpack Compose) és **iOS** (Swift, SwiftUI). Nincs fiók, nincs WebView, nincs Node.

A verziószám egy helyen van: a `.github/workflows/app-build.yml` `APP_VERSION` értéke (Android `versionName`, iOS `MARKETING_VERSION`, kiadás címe).

```
android/   Gradle projekt (Kotlin DSL) – nyisd meg Android Studióval
ios/       XcodeGen projekt (project.yml) – `cd ios && xcodegen generate`
```

## Állapot

Az Android-változat a GitHub Actions-ben épül és telefonon használatban van. Az iOS-változat kevésbé tesztelt, valós eszközön ellenőrizendő.

## P2P protokoll

Saját protokoll, Android és iOS egymással azonos (a régi Capacitor/trystero klienssel nem kompatibilis):

- jelzés: nyilvános **Nostr-relék** (`wss://relay.damus.io`, `nos.lol`, `relay.primal.net` – `-PnostrRelays=…`-szal cserélhető), ephemeral esemény `kind 29333`, címke `["x", topicHash]`, BIP‑340 aláírással;
- `topicHash = SHA‑256("ourplace/v1/topic/" + token)`, titkosítás: AES‑256‑GCM, kulcs `SHA‑256("ourplace/v1/key/" + token)`, tartalom `base64url(nonce‖ct‖tag)` – a relék csak ezt látják;
- kapcsolat: WebRTC adatcsatorna (`"pp"`), STUN Cloudflare/Nextcloud (nem Google), opcionális TURN (`-PturnUrls=…` Androidon, `Info.plist` `TURN_*` iOS-en); a kisebb azonosítójú fél ajánlatot tesz;
- **tartalék út (Android)**: ha 20 mp alatt nem jön létre közvetlen kapcsolat (pl. mobilneten, szolgáltatói NAT mögött), az üzenetek a reléken mennek át (`t: "msg"`, ugyanazzal a szobakulccsal titkosítva): helyzet legfeljebb 10 mp-enként, ismétlődő jelzések 15 mp-enként, a profilkép a méretkorlát miatt nem; a közvetlen kapcsolatot 2 percenként újrapróbálja;
- üzenetek: `{"a":"hello|loc|ctrl|ask|meet","d":…}`, a beérkező adatot a `PeerMessages.kt` / `Messages.swift` validálja;
- helyzet csak azonosított (hello-t küldött), nem kizárt társnak megy; kizáráskor a kapcsolat bomlik.

A szobakódok/QR-formátum (`TOKEN` vagy `TOKEN.gazdaKulcs`) és a `#szoba=…&nev=…&szin=…&gazda=…` link-formátum a régi appéval azonos.

**Ismert korlát:** a kizárt tag ismeri a szobakódot, ezért új eszközazonosítóval (pl. adattörlés után) újra csatlakozhat, és a `deviceId` nincs kriptográfiailag hitelesítve (egy szobatag kiadhatja magát másnak). Valódi visszavonáshoz szobakód-csere (gazda által aláírt „rekey”), a megszemélyesítés ellen eszközkulccsal aláírt `hello` kell – mindkettő protokoll-bővítés, mindkét platformon egyszerre.

**Csendben megszakadt kapcsolat**: alvás vagy hálózatváltás után a közvetlen (WebRTC) kapcsolat „nyitottnak” látszhat, miközben elnyeli az üzeneteket. Ha a helyzetkérésre 6 mp alatt semmi sem jön a társtól, a kérő bontja a kapcsolatot, és a kérést a reléken át újraküldi; a fogadó pedig, ha egy társ a reléken szól hozzá, miközben nála a közvetlen kapcsolat legalább 20 mp óta néma, szintén bontja, és a reléken felel. A közvetlen kapcsolat a szokásos újrapróbálással épül újra. (Korábban ilyenkor a lekérés csak az app újraindítása után sikerült.)

## Paritás

| Funkció | Android | iOS |
|---|---|---|
| Drift-szűrő (`DriftFilter`), saját helyek (tanulás/korrekció) | ✅ | ✅ |
| „Találjanak el hozzám”, útvonal-rögzítés, gyalogút, offline térkép | ✅ | ❌ (még nincs portolva) |
| OTA-frissítés | ✅ | ❌ (a platform nem engedi) |
| Közlekedési mód, hibrid irány, energiagazdálkodás, nyomvonal | ✅ | ✅ |
| Szobák: létrehozás/csatlakozás/QR/kód/link, szín, törlés, kilépés | ✅ | ✅ |
| Gazdai aláírt `close`/`kick` (ECDSA P‑256, P1363 – a régivel azonos formátum) | ✅ | ✅ |
| Megosztáskérés + értesítés | ✅ | ✅ |
| Háttérben futás | Előtér-szolgáltatás (location), wake lock, „Leállítás/Kilépés” akció | Háttérbeli helymód (`UIBackgroundModes`) |
| Iránytű, járás-jelzés, akkumulátor | ✅ | ✅ |
| Cím lekérés (beleegyezéssel) | ✅ | ✅ |
| Térkép | MapLibre Native | MapLibre Native |
| Privát kulcs tárolása | alkalmazás-privát tároló (PKCS#8) | Keychain |


## Érzékelők és hálózat (Android)

| Forrás | Mire használjuk | Engedély |
|---|---|---|
| **Iránytű** (forgatásvektor) | A kijelző-forgatáshoz igazítva (fekvő módban is jó), **mágneses elhajlással valódi északra korrigálva**; ha nincs forgatásvektor, gyorsulásmérő + mágnesesmező tartalék | – |
| **Gyorsulásmérő** | Járásminta (RMS + lépésütem) → `stepping` a drift-szűrőnek; **fizikai mozdulatlanság** (nem mozog a telefon → nem ritkítunk tévesen, a GPS-zaj nem mozgás) | – |
| **Lépésérzékelő** | Független, kis fogyasztású lépésbizonyíték (2,5 mp-es ablak) a gyorsulásmérős járás mellé | ACTIVITY_RECOGNITION |
| **Jelentős mozgás** (hardveres trigger) | Pontos módban ritkított GPS-ből azonnal 1 mp; takarékos módban a szüneteltetett GPS-t ébreszti | – |
| **Wi-Fi ↔ mobiladat** | Hálózatváltásnál / visszatérésnél azonnali P2P újracsatlakozás és újraközlés (`peers.wake()`) | ACCESS_NETWORK_STATE |
| **Wi-Fi hozzáférési pontok, mobilcellák, közeli Bluetooth LE eszközök** | Környezeti ujjlenyomat: ha legalább két csatorna érdemben megváltozik → mozgásjel (az energia-ütemezést gyorsítja). Az azonosítók eszközön belüli, sózott, rövid életű hash-ek. Kivétel: a Saját helyek Wi-Fi-felismerése (lásd lent), ahol a tanított minta állandó sóval hash-elve, a telefonon tárolódik | helyengedély, BLUETOOTH_SCAN (Android 12+) |

### Beillesztett hely bármilyen appból
A keresőmezőbe (vagy megosztással) bármilyen térkép- / navigációs link vagy koordináta beilleszthető: Google Maps (rövid link is, EU-s hozzájárulási oldallal is), Waze, Apple Térképek, OpenStreetMap, HERE, Bing, Mapy.cz, Yandex, Sygic, OsmAnd, geo:, Plus Code (rövid kód településsel is), MGRS (34TBT 83622 31887), UTM (34T 283622 5231887), tizedes fok vagy fok-perc-másodperc, akár szöveg közepén. Weboldalon vagy üzenetben rákattintva is felajánlódik az OurPlace (Google Maps, Waze, Apple, HERE, Bing, Mapy, Yandex, OsmAnd, Plus Codes linkek – az openstreetmap.org szándékosan nem, mert ott a fiókoldalak is ugyanazon a címen vannak, OSM-linket megosztással / beillesztéssel lehet átadni; google.navigation:, waze://, geo: sémák). Android 12+ alatt a webes linkekhez egyszer engedélyezni kell: Beállítások → „Térképlinkek megnyitása ezzel az appal” → Link hozzáadása. A településeket és irányítószámokat („8100” → Várpalota) az app a beépített táblából ismeri fel, internet nélkül: a build a GeoNames irányítószám-listájából (CC BY 4.0) készíti (`scripts/fetch-assets.py` → `assets/hu_places.tsv`). Ha a linkben nincs koordináta, a link vagy a megosztott szöveg helynevére keres; ha így sem, a linken kívüli szövegre – hibaüzenet nélkül.

### Fejlesztői fül: új hely az OpenStreetMapbe
Fejlesztői beállítások → „Új hely felvétele az OpenStreetMap-be”. A saját OSM-fiókkal (OAuth2 + PKCE, kliens-titok nélkül) bejelentkezve egy hiányzó hely beküldhető: a pont ott, ahol állsz, méteres finomhangolással (é/d/k/ny, 1/5/20 m), típus (hivatal, katonai iroda, cég, bolt, étterem, csak cím), név, cím (a település és az irányítószám előtöltve), megjegyzés. Beküldés előtt ellenőrzi, van-e már hasonló nevű hely 150 m-en belül; siker után kedvencként is elmenti. Az OurPlace saját, regisztrált OSM-alkalmazását használja (Client ID a `OsmAccount.DEFAULT_CLIENT_ID`-ben; átirányítás: `ourplace://osm-callback`, engedélyek: `read_prefs`, `write_api`). A kliens-titkot az app nem használja és nem tárolja (PKCE). Saját azonosító ott megadható. A token csak a telefonon van.

### Energia: pontos és takarékos mód

| Helyzet | GPS | Küldés | Érzékelők |
|---|---|---|---|
| **Pontos** – az app látható, VAGY navigáció fut, VAGY megosztás / élő lekérés közben egy társ épp nézi (az ő appja előtérben van) | mozgásban 1 mp; tartósan állva: navigáció 1 mp, látható app 3 mp, háttérben néző mellett **kikapcsolva** (csak pontos, ≤ 60 m-es helyzettel; különben 3 mp) – az első mozdulatra (lépés, mozdulatlanság vége, jelentős mozgás) azonnal 1 mp | mozgásban az előrejelzéssel szinkron (lásd lent); állva 8 mp-enként „még itt vagyok” | teljes (iránytű, gyorsulásmérő 50 Hz) |
| **Takarékos, mozgásban** – háttér, megosztás, senki sem néz | 10 mp (25 mp-es kötegekben) | nem küld (csak „elindult” jelzés; a legutóbbi helyzet frissen tartva a csatlakozó nézőnek) | iránytű ki, gyorsulásmérő ~16 Hz kötegelve (10 mp), Wi-Fi/BT-felmérés 2 percenként |
| **Takarékos, áll** – 1 perce áll, a telefon fizikailag sem mozdul | **kikapcsolva** | nem küld (nézőnek percenként „itt vagyok”) | lépés, járás, jelentős mozgás, cella-/Wi-Fi-váltás ébreszt |
| Nincs megosztás, nincs navigáció, háttér | nincs helymeghatározás | – | – |

A „nézem” jelzés (`watch`) P2P-üzenet: az előtérben lévő app 5 mp-enként küldi a szobáiba, háttérbe lépéskor `false`-t; a megosztó 20 mp-ig tekinti nézőnek a társat. Így ha valaki megnyitja az appot, nálad azonnal valós idejű lesz a helyzet és a navigáció; ha bezárja, visszaáll a takarékos mód. Navigáció és zsebmód mindig pontos.

**Gyors ébredés:** ha egy néző minket néz (a „hi”-ban `w` és `f`), vagy helyzetet kér tőlünk (`a`), az alvó telefon azonnal a reléken válaszol (bemutatkozás + utolsó helyzet, fél óránál frissebb, korjelzéssel), nem várva a közvetlen kapcsolatra; a friss GPS-pont 1–3 mp múlva jön, a reléken 3 mp-enként, a közvetlen kapcsolat felépülése után 1 mp-enként.

**Lekérés kikapcsolt megosztás mellett (csillag):** a társ kapszuláján hosszan nyomva „Lekérheti a helyzetemet”. Ha van csillagozott társ és a megosztás ki van kapcsolva, az app készenlétben marad (GPS nélkül, a CPU alszik, a szobákban marad). A csillagozott társ a nem megosztó személy kapszulájára koppintva kéri (vagy a „Helyzet lekérése” menüponttal): a helyzet csak neki megy (külön értesítés nincs: az állandó értesítés mutatja, ki látja épp), és csak amíg nyitott appal, bekapcsolt képernyővel nézi (a térképe rá áll). Ha kikapcsol a képernyője (az app előtérben marad), a lekérés szünetel, és bekapcsoláskor magától folytatódik; ha háttérbe teszi, vagy a térképen elnavigál róla, azonnal leáll; amíg ki van jelölve (követi) és nyitott, bekapcsolt képernyővel nézi, a lekérés él: ha bármiért leállt (háttér, zárolás, elveszett kapcsolat), visszatéréskor magától újra kimegy (15 mp-enként, amíg meg nem jön a helyzete), és a térkép rá áll; ha a társ már nem engedi (nem csillagozott / nincs engedélye), az automatikus újrakérés leáll (ő „megosztás leállt” jelzést kap); ha 15 mp alatt el sem kezdi nézni, szintén. A kérés alvó telefont is felébreszt (amíg a kérő appja nyitva van, legfeljebb 1 percig a jelentkezésben utazik; háttérbe téve a függő kérés megszűnik). Kikapcsolt megosztásnál a nézés nem ébreszti a telefont (nincs mit küldeni). Nem csillagozott társ kérése a szokásos értesítés marad. A csillag a társhoz is eljut (`trust`): nála a kapszulánk „lekérhető” feliratot kap, és nem kér engedélyt, csak lekér (üzenet helyett a kapszulán körbefutó fény jelzi, lásd lent). A kérés fogadója visszajelez (`askr`: `pull` elindult / `ask` engedélyt kért / `sharing` már megosztja / `noperm` nincs helyengedély / `nobg` nem „Mindig” a helyengedély), és a kérő ezt látja. A háttérből induló lekéréshez a „Mindig” helyengedély ajánlott.

**Lekérés a naplóból (energiatakarékos; úton élő):** tartózkodásnál a lekérés nem kapcsol be GPS-t, a válasz azonnal a tárolt állapotból megy (hely, mióta van ott, előző hely); úton élő mód fut, amíg a kérő néz:
- **Tartózkodásnál bizonyítékkal: GPS nélkül.** Bizonyíték: az utolsó ott mérés óta ugyanazon a Wi-Fi-hálózaton vagyunk megszakítás nélkül (hálózatonként azonosítva, így az autó hotspotja nem téveszti meg), vagy a jelentős-mozgás érzékelő azóta nem jelzett (a telefon nem mozdult). A pont ilyenkor a hely pontja (mentett helyen a tanított pont), most érvényesként.
- **Tartózkodásnál bizonyíték nélkül:** a csomag (a hely a valódi mérési idővel) után egy olcsó (Wi-Fi / cella) pont dönt: ott vagyunk → igazolt csomag; nem → élő mód.
- **Úton: élő mód** – ugyanaz, mint a megosztásnál nézés közben: 1 mp-es GPS, és a küldés a fogadó előrejelzésével szinkron (3–5 m-es vagy 7–15°-os eltérésnél, de legalább 5 mp-enként azonnal megy egy pont). A jelölő a kérőnél akadás nélkül halad, kanyarnál nem fut tovább (a fogadó legfeljebb 6 mp-ig jósol, a javítás ~1 mp-en belül jön, előreszaladásnál lassít, nem ugrik vissza). Régi pontot nem mutat (csak 1 percnél frissebbet); az élő pont 1–3 mp alatt jön. Ha a kérő abbahagyja a nézést, vagy megérkezünk (megerősített tartózkodás), a GPS leáll. Ha közben megmozdul a telefon, újra döntünk.
- A kérő 15 mp-enkénti ismételt kérése igazolt tartózkodásnál csak a csomagot frissíti (mérés nélkül). Látható appnál (fut a követés) a következő fix megy; úton a háttérbe tett app is élő marad, amíg néz.
- `nobg` csak akkor megy a kérőnek, ha 12 mp alatt nem ment friss (igazolt vagy most mért) válasz.

**Ritka helyellenőrzés bizonyítékkal:** készenlétben a félórás ellenőrzés is elmarad, ha a jelenlét bizonyított (ugyanaz a Wi-Fi / nem mozdult): a tartózkodás ilyenkor mérés nélkül is most ott mértnek számít (így egy későbbi indulás ideje sem csúszik vissza). Biztonsági háló: Wi-Fi-vel 4, csak mozgásjellel 2 óránként mégis mérünk. Jelentős mozgás után 3 perccel olcsó ellenőrzés jön (Wi-Fi nélküli helyen is percek alatt kiderül az indulás; az indulás ideje a Wi-Fi elvesztése, különben az első mozgásjel); ha a pont kint van, de az indulás még nem biztos, 2, úton / új helyen 6 perc múlva újra nézünk (az érkezés is hamar kiderül). A Wi-Fi elvesztése / visszatérése utáni műholdas ellenőrzés is elmarad, ha a telefon azóta nem mozdult (pl. éjjel újraindult a router). Egy otthoni éjszaka így ~28 helyett ~8 mérés.

**Küldés csak nézőnek:** a helyzet csak annak megy, aki épp néz (nyitott app, bekapcsolt képernyő, a képen vagyunk) – navigáció, saját követés, rögzítés közben is: a GPS ilyenkor nekünk fut. Az ismétlések (helyzet, navigáció) is csak a nézőknek mennek. A legutóbbi helyzet küldés nélkül is frissül: a csatlakozó néző azonnal ezt kapja (így kerül a térképére, és onnan nézheti). A „hi” fókusza a képen lévőkön kívül azokat is tartalmazza, akiknek még nem ismerjük a helyzetét; néző jelentkezésére csak megosztó (vagy lekért) telefon válaszol azonnal – a nem megosztót a nézés nem ébreszti.

**„Elindult” jelzés:** az elindulást a megosztó saját telefonja ismeri fel (legalább 90 mp megállás után – autóban 3 perc, hogy a piros lámpa és a dugó ne számítson – két, a megállóhelytől távoli, mozgó pont – Departure.kt), és csak egy kis jelzést küld (`dep`: ki, mikor; helyzet nélkül) minden szobatársnak a reléken át – az alvó, kapcsolat nélküli telefon is megkapja; 1 és 4 perc múlva megismétli (az ismétlés nem ad új értesítést). A társnál időpontos értesítés marad meg („Ági elindult · 18:42”); ha kíváncsi, rákoppint és megnézi.

**Újraindítás / frissítés után** (`BootReceiver`) a megosztás és a lekérhetőség magától folytatódik, megnyitás nélkül; ha a rendszer háttérből nem engedi a szolgáltatást (pl. nincs „Mindig” helyengedély), egy értesítés kér egy koppintást. **Takarékos módban a gyorsulásmérő kötegelve** adja a mintákat (legfeljebb 10 mp; a mérési idejük szerint feldolgozva), így a processzor közben alhat.

**Ki számít nézőnek:** csak az, akinek az appja előtérben van ÉS be van kapcsolva a képernyője (a zárolt képernyő fölötti megjelenítés kikapcsolt kijelzővel nem nézés), és csak azokat nézi, akik a térképén a képen (vagy a széle közelében) vannak, akit követ, vagy akinek a buboréka nyitva van. A képen kívüli társ takarékos marad; amint a képre kerül, 1 mp-en belül megkapja a „nézem” jelzést, és pontosra vált. A „hi” jelentkezés viszi, hogy a küldő néz-e és kit (`w`, `f`): a mélyalvó telefon csak erre ébred (korábban bármely jelenlévő vagy kapcsolódó társ felébresztette).

**A CPU csak pontos módban marad ébren** (látható app, navigáció, néző). Takarékos módban a szolgáltatás nem tartja ébren: a helyzetfrissítés (a műholdas pontok 25 mp-es kötegekben jönnek), a bejövő jelzés a relén és a mozgásérzékelő ébreszti, ilyenkor csak a feldolgozásig marad ébren: egy már kapcsolódó társ rendszeres „hi”-jánál 1,5 mp-ig, kapcsolatépítésnél, üzenetnél, illetve ha valaki minket néz vagy tőlünk kér, 10 mp-ig (4.3.5 előtt minden jelzés 10 mp-ig tartotta ébren: két pihenő telefon így percenként ~10 mp-re ébresztette egymást). Egy 4 percenkénti ébresztő frissíti a relékapcsolatokat, hogy egy néző megjelenése alvás közben is eljusson. Háttérben a „hi” jelentkezés ritkul (4 → 8 → 16 → 32 → 60 mp), előtérben marad 4 mp. Relénként egyetlen kapcsolat él az összes szobára.

**Mélyalvás álló helyzetben** (Beállítások, alapból ki): ha 10 perce szünetel a GPS (állsz, senki sem néz, nincs navigáció), a szolgáltatás elengedi a wakelockot, és a telefon teljesen elalszik; a P2P-kapcsolat ilyenkor megszakadhat. 5 percenként `AlarmManager`-ébresztés (Doze alatt az Android 9–15 percre is széthúzhatja): kb. 25 mp ébrenlét, újracsatlakozás, „itt vagyok”, és ha valaki néz, vissza pontos módba. Mozdulatra, lépésre, cellaváltásra azonnal ébred. **30% alatt, töltés nélkül** kikapcsolt kapcsolóval is működik.
| **Helyszolgáltató** | Fused (GPS + Wi-Fi + cella); **Google Play szolgáltatások nélkül** a platform GPS/hálózati szolgáltatójára vált; szimulált fixek eldobása; Doppler nélküli 0 sebesség = ismeretlen; forrásonkénti időbélyeg; 10 mp-es fix-hiánynál újrapróbálkozás | helyengedély |

A drift-szűrő (`DriftFilter.kt` / `DriftFilter.swift`) a két platformon szinkronban van (haladó járás-ablak, Doppler nélküli távoli klaszter, 1,4 m/s hamis Doppler elleni védelem).

**Autóban** (a közlekedési mód autó, még nem állt vissza gyalogosra) a szűrő másképp dolgozik (Android): megállva (lámpa, dugó) két Doppler-állás után a pont rögzül, és nem ugrál; induláskor két egymást követő ≥ 3,6 km/h-s (vagy egy ≥ 9 km/h-s) Doppler-mérés azonnal elindítja, a holtzóna és a testmozgás-bizonyíték nélkül, és az első fixektől van sebesség (nincs „0 km/h-val ugráló” pont). A jelölő az útra kerül: a térkép megjelenített úthálózatából a legközelebbi, ≤ 25 m-re lévő gépjárműút, mozgás közben a haladási irányhoz illő (saját és a társak jelölője is). Navigációs megérkezéskor vagy 3 perc állás után ez megszűnik; a kézzel választott autós mód marad.

Az új engedélyek az Engedélyek panelen külön sorként jelennek meg („Mozgásérzékelés”, „Közeli eszközök”); egyik sem kötelező, hiányukban az app a korábbi módon működik.

**iOS:** a hálózatváltás (`NWPathMonitor`) be van kötve; a CoreMotion (lépésszámláló/aktivitás) még hátravan.

## Ami nincs portolva

- **Napló/debug nézet** és a hibakereső réteg a térképen.
- A térképen a jelölők **monogramot** mutatnak (a profilkép a sávban és a listákban látszik). Egy jelölőn hosszan nyomva a választható színek körbe kiugranak belőle; koppintásra a szín azonnal érvényes, a korongok visszaugranak (bárhová érintve bezárul).
- Meghívó-link: `ourplace://join/#szoba=…` nyitja az appot; https-linkhez saját domain + Android App Link / iOS Universal Link kell.

## Korlátok (platform)

- **iOS** nem tart előtér-szolgáltatást: a háttérbeli helymód tartja életben a folyamatot; a WebRTC-kapcsolat háttérben így is megszakadhat – valós eszközön tesztelendő. A GPS-intervallumok iOS-en `desiredAccuracy` + `distanceFilter` közelítés.
- **Android 12+**: előtér-szolgáltatás csak látható alkalmazásból indítható → a megosztás-kapcsoló érintése indítja.
- Nincs push: megosztáskérés-értesítés csak futó alkalmazásnál érkezik (nincs szerver – ez a régi appra is igaz volt).

## GitHub Actions: APK, kiadással

Indítás: minden `main`-re érkező commit után magától (vagy Actions → „OurPlace build” → Run workflow):

- **verzió**: `APP_VERSION` (most 3.6.9) + build-szám (versionCode); **egyetlen APK** a verzióval és a dátumjelzővel (budapesti idő) a nevében: `ourplace-3.6.9-2026-12-09_1530.apk`;
- **Android**: saját OurPlace-aláírókulcs a `signing` ágon, mint a RepoPush-ban (alias `ourplace`). Az első futás egyszer legenerálja, AES-256-tal titkosítva a `signing` ágra teszi, a jelszót pedig az `ANDROID_KEYSTORE_PASSWORD` secretből veszi, vagy ha az nincs, mellé teszi (`keystore.pass`). Minden további futás ugyanezt tölti vissza. Utána `apksigner verify` + a tanúsítvány összevetése a kulccsal. **A `signing` ágat ne töröld**: új kulccsal aláírt APK nem települ a meglévő fölé;
- **iOS**: a workflow nem épít IPA-t (az `ios/` kód a repóban marad, kézzel Xcode-ban építhető). Build-csomag (artifact) sincs, mert a fiók közös tárhelykvótáját fogyasztaná;
- **kiadás** (Releases): cím `OurPlace 3.6.9 (#versionCode)`, címke `v3.6.9-<dátum>-<versionCode>`, benne csak az APK; csak sikeres build után készül.
- Opcionális titkok: `TURN_URLS`, `TURN_USERNAME`, `TURN_CREDENTIAL`.

**versionCode**: = futás sorszáma (+ `VERSION_CODE_OFFSET`, Settings → Variables, ha valaha kell). Az OTA csak nagyobb versionCode-ra frissít.

## OTA (megmaradt, Android)

Az app a `GITHUB_REPOSITORY` kiadásai közül a legújabbat nézi (`/releases/latest`), a címke végéről olvassa a versionCode-ot, és ha újabb, felajánlja a frissítést: letöltés folyamatjelzővel → rendszer-telepítő (FileProvider). Ellenőrzés: induláskor, előtérbe lépéskor (legfeljebb percenként), a háttérben 6 óránként és kézzel (Beállítások → Frissítés). Csak `https://github.com/.../releases/download/.../*.apk` URL fogadható el; ha a letöltés elbukik, a böngésző veszi át. iOS-en nincs önfrissítés (a platform nem engedi) – ott új `.ipa`-t kell telepíteni.

## Beállítások és fejlesztői beállítások

A **Beállítások** csak a felhasználónak szóló lehetőségeket tartalmazza: profil, szobák, navigáció és jármű, kedvenc helyek, saját helyek, engedélyek, súgó, térképlinkek, mélyalvás, frissítés, térkép forrása. A legalján a verzió és a build száma látszik; **háromszor gyorsan rákoppintva** nyílnak meg a **Fejlesztői beállítások** (a fejlécéből vissza a Beállításokba). Itt van minden, ami csak fejlesztéshez kell: a **traffipaxok megadása** és az **útvonalak betanítása** kapcsoló (alapból kikapcsolva: ilyenkor a kamera- és a sapka-gomb nem látszik a térképen; a már felvett traffipaxokra az app ettől még figyelmeztet, a betanított utakat a tervező ajánlja; egy futó betanítás kikapcsolva is leállítható), a betanítások és traffipaxok listája, a **nyomvonalak a térképen** (kinek a mozgása rajzolódjon élőben – hibakereséshez, pl. GPS-ugrálás vagy autós útra illesztés; a felhasználónak az útvonal-rögzítés való), új hely felvétele az OpenStreetMap-be, a mérés, valamint a szűrő- és az energia-napló másolása.

## Felület: az eredeti („Signal”) design átvétele

A natív UI az eredeti (webes) app felülete alapján készült, nem szabad értelmezésben:

- **Színek**: a `styles.css` oklch-tokenjei sRGB-re átszámítva (`Palette.kt` / `Palette.swift`), sötét és világos téma (a térkép-téma az egész felületet váltja). Újragenerálás: a tokenek a `scripts`-ben nincsenek, a fájlok a forrás értékeiből készültek.
- **Betűk**: Androidon a rendszer betűje + monospace a márkanévhez, alcímekhez és számokhoz (mint az AudioPull-ban); iOS-en DM Sans (törzs) + Space Grotesk (cím). **Ikonok**: ugyanaz a Lucide-készlet és verzió, mint a lucide-react-ben. Mindkettőt a `scripts/fetch-assets.py` tölti le (a CI minden build előtt lefuttatja; helyben: `python3 scripts/fetch-assets.py`). Letöltés nélkül a felület rendszerbetűvel és ikonok nélkül indul.
- **Elrendezés**: fejléc („OurPlace” márkanév, megosztás-kapszula, beállítások az online társak számával; a szobák a Beállításokból nyílnak) → lekerekített (28) térképablak, amelyen kívül a térkép **elmosva** látszik (veil) → iránytű és téma gomb jobbra fent, közlekedés-választó és címkérdés lent → személykapszulák (176×72) a sávban, szélein elhalványulva.
- **Térkép**: ugyanaz a stílus (OpenFreeMap dark) a webes `applyMapContrast` átszínezésével (víz, épületek, parkok, utak, feliratok +25%); avatár-jelölők, haladási irány nyíl, folyékony saját jelölő, hosszú nyomásra színválasztó kör, glow-os nyomvonal; a webes követés-logika (kézi mozgatás után 4 mp-re visszaáll, északra simítás, irány szerinti forgatás); személy-buborék (akku, távolság, cím, hol és mióta tartózkodik, előtte hol volt; úton: mióta és honnan indult). Egy helyen álló jelölők közül a követett személy van legfelül, alatta a saját: így az látszik és az koppintható.
- **Ablakok**: középre igazított üveg-ablakok (Üdvözlő, Engedélyek, Csatlakozás, Megosztás-QR lekerekített kóddal, Szobák, Beállítások → Saját helyek, Fejlesztői beállítások → Nyomvonalak), az eredeti szövegekkel; a szoba-sorok és szakaszok **harmónikaként** (240 ms) nyílnak, a nézetváltás és az ablak magassága lágyan igazodik.
- **Súgóbuborékok**: az eredeti üveges stílus, rövid szövegekkel, a képernyőn fentről lefelé végigvezetve az egész appon (13 lépés: színtéma, megosztás, beállítások, térképgombok, jelölő, közlekedés, útvonaltervező, cím, követés és lekérés, kapszula-menü, „elindult” értesítés, navigáció, háttérfrissítés); bármikor kihagyható, a Beállítások → Súgó újraindítja. Ha a tartalom bővül (`HINTS_VERSION`), egyszer magától újra elindul. Mini-bemutatók: a közlekedés-választó magától nyílik-csukódik, a jelölős lépésnél pedig a saját jelölőn látszik a hosszú nyomás (ujjnyomás-kör, majd kinyílik a színválasztó); a buborék ilyenkor a jelölő és a színkör fölött áll.
- **Monogram**: profilkép nélkül a kezdőbetű (kapszulán és térképjelölőn is) a térkép autópályaszámaihoz (M5) hasonló: vastag betű, a személy színével körberajzolva (sötét témában sötét, világosban fehér betűtest); minden avatarméreten arányos.
- **Kapszula-fény**: minden koppintott kapszulán egy – a személy beállított színével világító – fénycsík fut körbe a teljes kapszula körvonalán (egy folytonos, a lekerekítéseken is törésmentes csóva, fénylő fej, a kapszulán kívülre is dereng; 50%-os átlátszósággal, hogy ne legyen éles): jelzi, hogy a folyamat elindult. Lekérésnél (és a saját helyzet keresésénél) a fény addig kering, amíg a jelölő meg nem jelenik; sikernél még egy teljes kör, utána a kijelölő keret (szintén a személy színével) a teljes kapszulát körbefogja. Sikertelen lekérésnél (engedélyre vár, nincs engedély, 60 mp letelt) a megkezdett kör lefut, és a fény megáll. A futó lekérés 15 mp-es frissítése nem indít fényt.
- **Értesítések**: üveg-toast (akciógombbal, pl. „Megosztás”), rövid, csak a lényeg. Az állandó értesítés egyetlen sor: „Lekérhető vagy”, megosztásnál „Megosztod a helyzeted”, lekérés közben „X látja a helyzeted”, navigációnál a manőver.

**Eltérések** (őszintén): Androidon a valódi háttér-elmosás Android 12-től működik (régebbin csak árnyalás); a „hibakereső réteg” és a naplóküldés nincs portolva; a térképes jelölők betűtípusa a rendszer betűje; iOS-en a blur a rendszer `UIBlurEffect`-je (nem azonos sugár).

## Navigáció (Android)

A térkép jobb alsó sarkában lévő nagyítós buborék nyitja az útvonaltervezőt (a lap a billentyűzettel együtt emelkedik fel). Úticél: cím vagy hely keresése (Photon), saját hely, szobatárs mostani helye, vagy pont a térképen. Több megálló is megadható, a sorrend a fogantyúval húzva módosítható. Jármű: autó, **teherautó** (magasság, szélesség, hossz, össztömeg, tengelyterhelés, veszélyes áru – ezekkel kerüli a korlátozott és behajtani tilos utakat, az OSM-ben jelölt táblák alapján), gyalog, kerékpár; fizetős utak kerülése. Autóval és teherautóval idő- és kilométer-takarékosan tervez: autópálya / főút előnyben, földút (burkolatlan út) kizárva, lakóövezeti utca kerülve, a kiindulást és a célt rendes útra illeszti (nem szervizútra / földútra), és a leggyorsabb változat a javasolt. Két pont között a tervező alternatívákat is ad (koppintással választható a listában vagy a térképen). A tervezőben választott jármű csak az adott tervezésre szól: új tervezésnél (üres tervezőnél) az alapértelmezett jármű (alapból autó) áll vissza, így egy gyalogosan felejtett beállítás nem viszi kisutakra az autópályán; a már megadott megállókkal készült terv a saját járművével marad (az alapértelmezett a Beállítások → Navigáció alatt módosítható). Az útvonal idő szerint a leggyorsabb (a fizetős autópályák teljes értékű útnak számítanak, hacsak nem kapcsolod be a fizetős utak kerülését); navigáció közben a hátralévő időt az eddigi tényleges tempódhoz igazítjuk (a tervező élő forgalom nélkül, a megengedett sebességgel számol). Autónál a tervező a második véleményt is kéri az OSRM-től; ha az jelentősen (≥ 3 perc és ≥ 10 %) gyorsabb utat talál, azt javasolja, kisebb előnynél alternatívaként mutatja (az útvonalkártyán „OSRM” címkével).

Navigáció közben fent felugró sáv mutatja a következő manővert (ikon, távolság, utasítás), lent az érkezést; a telefon felolvasója magyarul, saját rövid mondatokkal mondja be az irányokat (kapcsolható): manőver után „Haladjon tovább a Csillagfény utcán 2 kilométert, majd forduljon jobbra a Fő utca felé”, gyors úton 3 és 1 km-rel előtte, városban pár száz méterrel előtte, a ponton „Forduljon jobbra” (közeli második manőverrel: „…, majd utána balra”); autópályáról letérésnél „hajtson ki a jobb oldali kijáraton” (informatívban a kijárat számával és irányával; autópályáról autópályára „tartson jobbra”), körforgalomnál „hajtson ki a második kijáraton”; névváltásnál nem szól. Három bemondási mód (navigáció közben a lenti sávon egy koppintással, a tervezőben és a beállításokban is választható): **Informatív** (utcák, útszámok, kijárat száma, település), **Normál** (alap: az út nevét egyszer mondja, utána csak az irányt és a távot, kijáratnál „hajtson le a jobb oldali kijáraton”), **Navigáció** (csak az irány: 3 km-nél, 1 km-nél és ott; körforgalomnál a kijárat sorszáma). A kamera az útvonal irányába fordul, a jelölő a térképablak közepe alatt van (előre több látszik), autózásnál kicsit távolabbi zoommal. Álló helyzetben, ha a telefon leállítja a műholdas frissítést, de a gyorsulásmérő szerint sem mozdul, a helyzet „élő” marad, és az állandó értesítésben is a következő manőver látszik. Ha navigáció közben frissül vagy bezáródik az app, újraindításkor kérdés nélkül folytatja az utat a hátralévő megállókkal (12 órán belül; Beállítások → Navigáció és jármű alatt kikapcsolható). Letérésnél újratervez a menetirány figyelembevételével; megállónként jelzi a megérkezést. Bekapcsolt megosztásnál a szobatársak látják az úticélt, a várható érkezést és a még hátralévő útvonalat (szaggatott vonal a színeddel; a személysávban „→ úticél · érkezés”). Az alkalmazás értesítései is ilyen felülről beúszó sávként jelennek meg. Letérés után az újratervezés a haladási irányba számol (GPS-menetirány alapján): az előttünk lévő úton keresi a leggyorsabb utat a célhoz; visszafordulást csak akkor javasol, ha az jóval gyorsabb (legalább 3 perccel és 30 %-kal), és nem gyors úton (80 km/h felett) megyünk.

**Letérés az autópályáról.** Ha navigáció közben lehajtasz az autópályáról (dugó, baleset, útlezárás), az újratervezés nem visz vissza, hanem autópálya nélkül, főutakon vezet tovább (a tervező nem lát forgalmat, ezért ezt te döntöd el azzal, hogy lehajtasz). Közben legalább 2 km-enként megnézi, hogy az előtted lévő útról felhajtva az autópálya jóval (legalább 4 perccel és 12 %-kal) gyorsabb-e; csak akkor kérdezi meg „Vissza az autópályára?” (Igen / Nem, legfeljebb kétszer, „Nem” után legalább 3 percig nem). Ha nem gyorsabb, nem kérdez.

**Manőver-zoom.** Navigáció közben a kamera a következő érdemi manőver (forduló, lehajtó, felhajtó, körforgalom, érkezés) pontjához közeledve lineárisan közelít (a sebességtől függően 60–250 m-en át, a csúcson gyalogos-szintű nagyítással, járműtől függetlenül), a manőver pontja után pedig ugyanígy, lineárisan engedi vissza a normál (sebesség szerinti) zoomra (ennek hossza a közelítés 60 %-a).

**Útvonal betanítása** (fejlesztői funkció: Fejlesztői beállítások → „Útvonalak betanítása” kapcsoló, alapból ki; a már betanított utakat kikapcsolva is ajánlja a tervező). Navigáció közben a térkép jobb alsó sarkában (az útvonaltervező buborék és az érkezési idő / hátralévő km sáv fölött) lévő sapka-gombbal elindítható a betanítás: attól kezdve nem tervezünk újra, a megtett utat pedig sárga vonallal rajzoljuk. Ugyanarra a gombra koppintva (vagy megérkezéskor / a navigáció leállításakor) a rögzítés lezárul, és mentődik a telefonra: az úticél, az eredeti tervezett útvonal és a betanított út egyaránt. Ugyanahhoz az úticélhoz a következő tervezésnél, ha a tervezett út áthalad a betanított szakasz elején, a tervező a betanított úton át számol („Betanított” címke, ez az első javaslat), a saját útja pedig „Tervező eredeti” alternatívaként megmarad, így visszaválthatsz. A Fejlesztői beállítások → Betanítások és traffipaxok alatt a bejegyzések törölhetők, és vágólapra másolhatók (JSON): a teljes bejegyzés, vagy csak az útszakasz (a tervezett megfelelő szakasszal együtt). Az adatok csak ezen a telefonon maradnak.

**Útvonal:** a navigációs vonal a téma kiegészítő színében fut, hogy erősen elváljon az utaktól: lilához zöld, kékhez sárga, sárgához kék, zöldhöz rózsaszín-bíbor, korallhoz türkiz (világos térképen sötétebb árnyalat).

**Műholdas mód:** a térkép jobb felső gombjai között (az iránytű és a nap/hold alatt) a műhold-gomb ki/be kapcsolja a légifotót. Elsődleges forrás a **MapTiler** műholdkép (kulccsal: `MAPTILER_KEY` GitHub-titok, vagy Beállítások → Navigáció → Műholdkép; sok helyen egészen közelig éles), tartalék az **Esri World Imagery** (kulcs nélkül) – ha nincs kulcs, vagy a MapTiler elutasítja (hibás kulcs, elfogyott keret; félóránként újra megnézi). A forrás a térkép alján kiírva. Az utak, útszámok, feliratok, jelölők és a tervezett út a képen maradnak, a kisebb utak áttetszőbben. Beállításként megmarad. Közelről (16,5-ös nagyítástól) területenként egyszer megnézi, van-e élesebb kép: a 19-es, majd 18-as szinten két szomszédos csempét tölt le, és ha bájtra azonosak, az a „Map data not yet available” helyettesítő kép. Ahol van éles kép, egészen közelig tiszta, ahol nincs, a 17-es képet nagyítja (helyettesítő felirat sehol).

**Hazai légifotó:** a réteg-gomb sorban vált: térkép → műholdkép → légifotó → térkép. A légifotó a FÖMI (ma Lechner Tudásközpont) archív, 10 évnél régebbi, törvény szerint díjmentesen hozzáférhető ortofotója az OpenStreetMap Magyarország csempeszerveréről: alul a 2016-os országos (40 cm/pixel), fölötte, ahol van, a lombtalan 20 cm/pixeles sorozat. Ez a legélesebb elérhető kép, de 2015–2016-os: az azóta épült házak hiányozhatnak. A szerver önkéntes közösségi szolgáltatás, kíméletesen (csak bekapcsolva, közelről) használjuk.

**Tájékozódás távolról:** a térkép kistávolságból is mutatja, hol vagy: a települések beépített területe halvány foltként (6-os nagyítástól), az erdők (7-estől), a fő- és mellékutak vékony vonallal (7-estől), a településnevek pedig a méretük szerint (város 6-tól, kisváros 8-tól, falu 10-től). Közelről a stílus saját, részletes rétegei veszik át.

**Autópályák:** az utak a színtéma kiemelő színének árnyalatait kapják (sötét és világos térképen is): az autópályák (M0, M5, M7…) magát a színt, vastagabb vonallal, a gyorsforgalmi / főutak (trunk, pl. a 8-as 2×2 sávos része) világosabb, a többi főút tompított árnyalatot; rajtuk útszám-tábla. Ez az egész térképen így van, nem csak a tervezett úton.

**Térkép a tervezett úton:** az útvonal mentén táblaszerűen látszanak az útszámok (M5, M7, 7…), közelítve (14-es zoomtól) az utcanevek is végig.

**Kedvencek és előzmények:** a tervező üres keresőnél és gépelés közben is elsőként ajánlja az Otthont, a Munkahelyet, a csillagozott helyeket és a korábbi úticélokat (gyakoriság + frissesség szerint). Az Otthon / Munkahely gombbal (ha még nincs mentve) a következő választott hely vagy a jelenlegi helyzet mentődik; a megálló csillagával kedvenc lesz; az „Itt parkolok” elmenti a parkolót, a „Vissza az autóhoz” odanavigál. Egy helyet, ahova már legalább háromszor navigáltál, a tervező felajánl mentésre. Kezelés: Beállítások → Kedvenc helyek és előzmények.

**Google Maps / Waze:** a keresőbe beírt vagy beillesztett koordinátát („47.4979, 19.0402”, „47°29'52"N 19°02'24"E”), Google Maps-linket (a helynévvel együtt) és Waze-linket felismeri; a rövid maps.app.goo.gl linket kibontja (csak az átirányítást követi). A Google Maps és a Waze „Megosztás” menüjéből, illetve geo: linkkel közvetlenül az OurPlace-be küldhető a hely: úticélként nyílik meg a tervezőben.

Szolgáltatók: útvonal – Valhalla (FOSSGIS, `valhalla1.openstreetmap.de`; ha nem érhető el, kétszeri próba után tartalékként a FOSSGIS OSRM-szervere, `routing.openstreetmap.de` – ott teherautó-korlátozás nincs, ezt a tervező jelzi), keresés – Photon (komoot). Kulcs és fiók nélkül; tervezéskor a megállók és a helyzeted ezekhez kerül. A térkép forrásai a Beállítások → Térkép forrás alatt vannak.

## Forgalmi infó (navigáció)
Autós és teherautós tervezésnél és navigációnál az útvonalon lévő forgalmi események (baleset, torlódás, lezárás, útépítés, lerobbant jármű, időjárás) figyelése, alapból bekapcsolva (Beállítások → Navigáció → Forgalmi infó).
- **Források**: elsőként a **TomTom** Traffic Incidents API (élő adatok; napi 2 500 ingyenes kérés kulcsonként). A kulcs a buildbe kerül: alapból a `build.gradle.kts`-be írt kulcs, amit a `TOMTOM_KEY` GitHub-titok felülír (kulcscserénél elég a titkot megadni); a beállításokban saját kulcs is megadható. Ha nincs kulcs, vagy a keret elfogyott / a kulcs hibás (HTTP 401/403/429, utána 1 óráig szünetel), a tartalék az **Útinform** (Magyar Közút, Nemzeti Adathozzáférési Pont, országos „Útinform datex” csomag, DATEX II v2.3, 5 percenként frissül): a feliratkozás letöltési címe a buildbe kerül (`NAP_URL` titok felülírja; a beállításokban saját is megadható). A feldolgozás a pointCoordinates pontokat veszi (a szakasz eleje / vége a startPointOfLinearElement / endPointOfLinearElement szerint), és csak a most érvényes (legfeljebb 10 percen belül kezdődő, le nem járt) eseményeket; az országos lista (tömörítve) 5 percig gyorsítótárazva. Az Útinform csak az országos közúthálózatot fedi.
- **Indulás előtt**: a tervező a kiválasztott változatra lekérdezi az eseményeket (az első 400 km-en, 50 km-es téglalapokban: egy út 1–8 kérés), kiírja („Forgalom: 2 esemény · +15 perc”, eseményenként egy sor), és felolvassa az összefoglalót („Az útvonalon 2 forgalmi esemény van. 12 kilométer múlva torlódás az M5-ös autópályán, 3 kilométer hosszan, körülbelül 9 perc késés…”), így a változatok között aszerint lehet választani.
- **Navigáció közben**: az előttünk lévő 60 km-t 5 percenként frissíti (hiba után 2 perc múlva újra), és időben szól: az új eseményről azonnal, majd minden eseménynél távolról (kb. 3 perc menetidőnyire, 2–8 km) és közelről (kb. 45 mp-nyire, 400 m – 1,5 km); ha figyelmeztetés nélkül érünk oda, benne is („Torlódás, még 2,5 kilométer.”). Csak a mi menetirányunk eseményei számítanak (a szemközti pálya vonalas eseménye kiesik).
- **Elkerülő**: ha az úton legalább 5 perc késés (vagy útlezárás) van, a tervező elkerülőt keres: a legsúlyosabb (legfeljebb 3) esemény elejét kizárja (500 m-es, ±12 m-es sokszög, Valhalla `exclude_polygons`), újratervez, az elkerülő saját eseményeit is lekérdezi, és csak akkor ajánlja / vált rá, ha a forgalommal együtt is legalább 5 perccel és 10 %-kal gyorsabb. A tervezőben „Elkerülő” címkével az első (kiválasztott) változat lesz, és bemondja: „Elkerülő útvonalat javaslok, körülbelül 15 perccel gyorsabb.” (10 percnél nagyobb késésnél, ha nincs jobb: „Gyorsabb kerülőút nincs.”). Navigáció közben minden frissítés után (legfeljebb 4 percenként) ugyanígy mérlegel, és ha megéri, **megkérdezi** hangon és kártyán („8 kilométer múlva baleset az M5-ös autópályán, körülbelül 25 perc késés. Kerülő úton körülbelül 12 perccel gyorsabb. Szeretné kerülő úton folytatni?” – Igen / Nem). Igen: átvált a kerülőre; Nem, vagy 1 percig nincs válasz: marad az útvonalon (elutasítás után 10 percig csak legalább másfélszeres nyereségnél kérdez újra). Elfogadás után a kizárt szakaszok a navigáció végéig érvényesek, így egy letérés utáni újratervezés sem visz vissza a dugóba. Ismeretlen késésnél a baleset 10 percnek, az útlezárás 2 órának számít.
- **Adatvédelem**: a TomTom csak az útvonal téglalapjait kapja (azonosító nélkül); az Útinform-lista az egész országé (5 percig gyorsítótárazva).

## APK-méret

Csak `arm64-v8a` natív könyvtárak kerülnek az APK-ba (minden mai telefon ilyen; 32 bites és x86 eszközre nem telepíthető), tömörítve (`useLegacyPackaging`). A Nostr-aláírás (BIP-340) saját secp256k1-kóddal megy, a BouncyCastle kikerült. A legnagyobb tétel a WebRTC és a MapLibre natív könyvtára.

## Név: OurPlace

Az app minden szinten **OurPlace** (korábban Private Place): `applicationId` / Kotlin-csomag / iOS bundle ID `hu.ourplace.app`, saját aláírókulcs (`signing` ág), meghívó-link `ourplace://`, titkosítási címkék `ourplace/v1/…`, név, fejléc, ikon, fájlnevek, kiadáscím, iOS-projekt (`ios/OurPlace`). Új appként települ a régi Private Place mellé; a két app szobái nem látják egymást (más titkosítási címke), ezért mindenkinek az OurPlace-re kell váltania.

**Ikon:** teli, témaszínű, középen lyukas helyjelölő, alacsonyabb csúccsal (`res/drawable/pp_fg_*.xml`, `ic_stat.xml`, iOS: `AppIcon`).



A felület az AudioPull (RepoPush) designját követi: mélyszürke háttér (#0C1014) három lágy, témaszínű háttérfénnyel és finom szemcsével, matt üvegkártyák, 16 / 24 dp-s lekerekítés, lenyomásra összehúzódó gombok rezgéssel, valódi háttér-elmosás az ablakok mögött (Android 12+). Fejléc: nagy, monospace **OurPlace** márkanév jellel, jobbra a megosztás-kapszula és a 44 dp-s beállítások gomb; a kapszula csak a köztük maradt helyen nyílik ki (rövid felirattal), a márkanevet nem szűkíti. Margók: a biztonságos terület + oldalt 9 dp, fent 12 dp, a sorok között 12 dp.

A fejlécben lévő **OurPlace** névre duplán koppintva a színtémák sorra váltanak (alap zöld, korall, égkék, nap, ibolya). A téma a kiemelő színt (gombok, kijelölés, saját jelölő, megosztás-kapszula), a háttérfényeket és a márkajelet cseréli; a sötét / világos alapot továbbra is a térkép nap / hold gombja adja. **A sötét és a világos alap is a téma árnyalatát követi** (a felület és a térkép alaptónusai is; víz és park természetes színben). Sötétben: zöldnél erdőzöld, korallnál barnás-bordó, égkéknél éjkék, napnál meleg barna, ibolyánál lilás mélyszürke – a világosság és a kontraszt a régi (szöveg ~15:1, térképfeliratok ~13,7:1). **A világos alap szemkímélő**: nem fehér, hanem tompított, színezett (zöldnél zsálya, korallnál barack-homok, égkéknél párás kék, napnál meleg krém, ibolyánál levendula) – az utak nem vakítanak. A legvilágosabb felület is csak ~72%-os fényerejű; a szöveg sötét, de nem fekete (~9:1), a halvány szöveg és a kiemelő szín legalább 4,5:1 kontrasztú (OKLCH-ból számolva, `oklch()`). Az állapotsor ikonjai az app témáját követik (világos témán sötétek, sötét rendszertémánál is). Az indítóikon a témát követi (témánként egy activity-alias; a váltás az app háttérbe kerülésekor történik). Színek: `ui/Palette.kt` (`ThemeId`), ikonok: `res/drawable/pp_fg_*.xml`.

## OTA-frissítés: letöltve megmarad

**Háttérfrissítés (Android 12+):** az app érintés nélkül frissíti magát. A rendszer ütemezője 6 óránként (mobilneten és Wi-Fin is) megnézi a legújabb kiadást, letölti, és megerősítő ablak nélkül telepíti (`UPDATE_PACKAGES_WITHOUT_USER_ACTION`, PackageInstaller-munkamenet) – de csak amikor nem zavar: az app nincs előtérben, nincs navigáció, senki sem néz és nem kért le. Ha előtérben talál új verziót, nem dob fel ablakot: letölti, és bezárás után fél percen belül feltelepíti. Telepítés után a megosztás magától folytatódik (`BootReceiver`), a következő megnyitáskor „Frissült: v…” jelzés jön. Ha a rendszer mégis megerősítést kér (vagy háromszor elbukik), arra a verzióra a szokásos ablak jön; az eseményeket a Szűrő napló „frissítés:” sorai mutatják. Feltétel: az „Ismeretlen alkalmazások telepítése” engedély az OurPlace-nek, és hogy legalább egyszer már a megszokott módon feltelepült egy ilyen verzió. A Play Protect ettől még átvizsgálhatja az új buildet.

A letöltött APK az app saját tárhelyén (`files/updates`, nem a gyorsítótárban) marad, amíg az új verzió fel nem kerül. Ha a frissítést „Később”-re halasztod, vagy a telepítés megszakad, a következő megnyitáskor újra letöltés nélkül felajánlja („Frissítés letöltve – Telepítés / Később”). A megszakadt letöltés folytatódik; telepítés előtt ellenőrzi, hogy a csomagban a várt verziószám van.

## Saját helyek: Wi-Fi-felismerés (Android)

Bent a GPS 10–25 m-t téved, és a falak miatt egy irányba húz – gyakran a szomszéd felé. A Saját helyek egy pontján a **Wi-Fi tanítása itt** gomb elmenti a látható hálózatok mintáját (melyik hálózat milyen erős). Ha a telefon később ezt a mintát látja, a megjelenített (és a társaknak küldött) pont a kijelölt ponton marad, bármit mond a GPS.

- **Szobánként**: a ház túlsó felén más a minta, ott külön pontot érdemes tanítani (a felismerés a legjobban egyező pontra tesz). 2–3 tanítás pár perc különbséggel pontosítja a mintát.
- **Szomszéd**: ugyanazok a hálózatok ott 20–30 dBm-mel máshogy látszanak, ezért nem ismeri fel (a pontszám az erős jeleket súlyozza).
- **Séta**: ha lépéseket érzékel és a szűrő mozgást lát, nem rögzít – a kimenet a házból látszik. Ha a GPS a hely sugarán túl még 60 m-nél messzebb mutat, szintén nem.
- **Háttérben** az Android ritkán keres Wi-Fi-t; 3 percnél régebbi felmérés nem számít, ilyenkor a GPS dönt.
- **Adatvédelem**: a hálózatok azonosítója telepítésenként sózott hash, csak a telefonon tárolódik; a megosztott mérésben újra-hash-elve szerepel.
- Logika és küszöbök: `domain/WifiPlaces.kt`.
- **Mióta vagy ott**: lásd lent, az „Érkezés és indulás” részt.

## Érkezés és indulás (bármely helyen)

Nem csak a saját helyeken: a telefon minden helyen észreveszi, ha ott maradsz, és azt is, mikor indultál el. A saját telefon számolja és küldi (`domain/Visits.kt`), a társ csak megjeleníti.

- **Érkezés**: ha 5 percig egy ~100 m-es körön belül maradsz, ott tartózkodsz; az érkezés ideje az első ott mért pont. A piros lámpa vagy egy rövid megállás nem számít. Saját helyen (pl. Otthon) a hely neve látszik, és a hely saját sugara számít; ha a tanított Wi-Fi ismer fel, rögtön érvényes.
- **Indulás**: ha 60 mp-ig kint vagy (vagy egy ritka mérés messze mutat), a tartózkodás lezárul; az indulás ideje a Wi-Fi elvesztése (ha az közé esik), különben az utolsó bent mért pont.
- **Mi megy át** (a megosztott helyzetben és lekéréskor is): a mostani tartózkodás (hely, név, mióta) és az előző (hely, név, mettől meddig). A buborékban: „Otthon: 13:13 óta” vagy „Itt: 14:02 óta”, alatta „Előtte: Otthon · 08:10 – 12:00”. Névtelen előző helynél a cím (ha a címek be vannak kapcsolva), különben a távolság („1,2 km-re innen”).
- **„~” jel**: becsült időpont. Kikapcsolt megosztásnál ritkák a mérések, ezért az érkezés vagy indulás csak két mérés közé tehető; ilyenkor a pontosan nem ismert időt „~” jelöli.
- **Kikapcsolt megosztásnál** (készenlétben) a telefon ritkán egy-egy pontot kér: a Wi-Fi elvesztése után 4 (szükség esetén 8) perccel műholdasan, a visszatérése után 20 mp-cel, és 30 percenként energiatakarékosan (Wi-Fi / cella). Az éjszakai Wi-Fi-kiesés nem számít indulásnak (a pont ilyenkor bent van). A Szűrő naplóban „helyellenőrzés” sorok látszanak.
- **Régebbi verzió**: a régi „Otthon: … óta” adat átkerül; egy régi appot használó társnál csak a saját helyek neve látszik, az előző hely nem.

## Saját napló (Android)

A saját kapszulán hosszan nyomva a menü legalsó pontja a **Napló**: hol voltál, mennyi ideig, mennyit utaztál. Csak ezen a telefonon van (`files/journal.json`), senkinek sem megy el; a menüben törölhető.

- **Mit rögzít**: minden tartózkodást (lásd fent: bármely hely, ≥ 5 perc), az utakat (mért hossz, közlekedési mód, érintett települések – követés közben a mérésekből; kikapcsolt megosztásnál légvonalban, „~”), és az adathiányt (70 percnél hosszabb mérésszünet úton: kikapcsolt / lemerült telefon). Logika: `domain/Journal.kt`, rögzítés: `data/JournalRecorder.kt`, ablak: `ui/JournalUi.kt`.
- **Diagram**: Nap / Hét / Hónap / Év váltó. Az év hónapokra, a hónap hetekre (a hónapra vágva, pl. „28–31.”), a hét napokra bomlik; egy oszlopra koppintva lefúr, a „Vissza” sor és a vissza-gesztus visszalép; a nyilakkal lapozol. Hosszan nyomva egy oszlopon az értékei látszanak. A nap 24 órás sáv a „most” jelöléssel. Színek: **otthon** (a téma színéhez legközelebbi), **más helyeken**, **úton**, szürke: **nincs adat**; az üres sáv a napló előtti vagy jövőbeli idő. A színhármas színtévesztéssel is elkülönül, sötét és világos módra külön lépcsőzve.
- **Helyek neve**: mentett hely neve; különben utca és település (az utcanév a Nominatimtól, csak ha a címek engedélyezve vannak), különben település (offline jegyzékből). **Göngyölítés**: ugyanazon a helyen (ugyanaz a mentett hely, utca vagy település) egymás után töltött idő egy sor, ha közben legfeljebb 10 percig voltál úton; ha közben máshol jártál, az újabb látogatás külön sor. A heti / havi / éves nézet helyenként összegez, a látogatások számával.
- **Otthon**: az „Otthon” nevű saját hely, illetve a kedvenc Otthon (útvonaltervező) 150 m-es körzete; utólag beállított otthonra a régi bejegyzések is otthonnak számítanak.
- **Ami a társakhoz megy** (a napló állapotából, minden helyzettel és lekéréskor): a mostani tartózkodás és az előző. Úton a buborékban: „Úton: 34 perce · Indult: Otthon, 08:10”.
- Megőrzés: három év.

## Sebességhatár-túllépés jelzése

Navigáció közben (autó) a sebességhatár-táblára **hosszan nyomva** három ikon ugrik fel: **hangszóró** = szöveges jelzés („Túllépted a sebességhatárt.”, alap), **felkiáltójel** = csak hangjelzés, **áthúzott hangszóró** = ki. A jelzés akkor szól, ha a sebesség 3 km/h-nál is több a határnál, és ez legalább 3 mp-ig tart; egy túllépésre csak egyszer; újra csak akkor, ha közben a sebesség a határ alá ment. Ha a navigáció bemondása ki van kapcsolva, a szöveges mód hangjelzésre vált. Logika: `Navigator.checkSpeedWarn`, beállítás: `Prefs.speedWarn`.

## Élő mód: előrejelzés (dead reckoning)

Élő módban (valaki néz / navigáció / képernyő) a GPS mozgás közben 1 mp-es – így a fordulás, lassítás ~1 mp-en belül kiderül –, de a küldő **csak eltérésnél** küld (`shouldSendLive`): ha a valós hely 5 m-nél jobban eltér attól, amit a fogadó az utolsó csomagból (hely + sebesség + irány) jósol, az irány 15°-nál többet fordult, a sebesség 20%-nál (min. 1 m/s) többet változott, de legfeljebb 5 mp-enként és legalább 1 mp különbséggel. A fogadó jelölője két csomag között a jósolt úton halad tovább (`predictPosition`, legfeljebb 6 mp-ig, 1 m/s alatt nem), új csomagnál ~200 ms-os simítással korrigál; 150 m-nél nagyobb eltérésnél odaugrik. Egyenes úton ~5 mp-enként, kanyarban azonnal jön csomag; a fogadó jelölője így legfeljebb 1–2 mp-nyi utat fut túl egy fordulónál, és előreszaladás után lassít, nem ugrik vissza (`fadeOffset`; visszaugrás csak 150 m feletti eltérésnél, hosszabb kimaradás után). Navigáció közben a jóslás a megosztott útvonalat követi (kanyarban sem kell külön csomag). A saját jelölő animációja változatlan. Tesztek: `DeadReckoningTest`.

## Mélyalvás: könnyű ellenőrzés

Mélyalvásban a telefon 2 percenként (ha az elmúlt fél órában néztek, percenként) kb. 9 mp-re ébred, és **csak a Nostr-reléken hallgatózik**: a szobában lévő társ, ha épp nézi az appot, 4 mp-enként „hi” jelzést küld. Ha hall ilyet (vagy már él kapcsolat), teljesen felébred (25 mp, P2P újraépül, élő mód); ha nem, azonnal vissza az alvásba. Az Energia-napló számolja az ellenőrzéseket és a találatokat (`PeerManager.lightCheck`, `WebRtcTransport.peek`, `deepSleepPulseMs`). Az Android mély Doze alatt a riasztásokat széthúzhatja; ilyenkor a Samsung „Korlátozás nélkül” akkumulátor-beállítás segít.

## Energia-napló és forgatókönyv-tesztek

Fejlesztői beállítások → **Energia-napló másolása**: naponta (7 napig) összegzi, mennyi időt töltött az app élő / takarékos / GPS-szünet / mélyalvás módban, mennyi volt a GPS és a (becsült) wake lock ideje, a navigáció, a küldött helyüzenetek száma, a rövid háttér-ébrenlétek okonként, a relé-megszakadások száma (`AwakeLedger.kt`) és az akku változása (`PowerStats.kt`, 3 mp-es mintavétel; a „nem mért” idő az, amikor a folyamat nem futott). A CI az `android/app/src/test/.../PowerScenarioTest.kt` forgatókönyveit is lefuttatja (ki néz, mozgunk-e, képernyő, mélyalvás-szabályok); a teszt hibája nem állítja meg az APK-építést.

## Mérés (a helymeghatározás hangolásához)

1. **Rögzítés a telefonon:** Fejlesztői beállítások → *Mérés rögzítése* → Indítás. A térkép tetején megjelenő sávon jelöld, mit csinálsz: *Bent állok*, *Kint állok*, *Sétálok*, *Járműben*, *Egyéb*. A felvétel a drift-szűrő minden bemenetét tartalmazza (nyers fixek, lépés- és mozdulatlanság-jelzés, iránytű, GPS-intervallum, műholdak száma és jelerőssége), és a szűrő tiszta indulásával kezdődik, így pontosan visszajátszható. Csak a telefonon tárolódik.
2. **Megosztás:** Fejlesztői beállítások → Mérés → megosztás ikon. **Anonimizált** másolat megy ki: a hely egy véletlen pontra, az idő véletlen napokkal tolódik el; a méterben mért geometria pontosan megmarad, ezért a szűrő ugyanúgy viselkedik rajta.

## Build

```bash
# Android
cd android && gradle wrapper && ./gradlew :app:assembleDebug
# opcionális: -PturnUrls=turn:host:3478 -PturnUsername=… -PturnCredential=… -PnostrRelays=wss://a,wss://b

# iOS
brew install xcodegen && cd ios && xcodegen generate && open OurPlace.xcodeproj
```

Mélyebb architektúra-részletek: `ARCHITECTURE.md`.
