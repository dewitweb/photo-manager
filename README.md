# Photo Manager

Photo Manager is een foto-app voor Android waarmee je met vegen snel door je foto's en video's gaat en ze opruimt. Daarnaast kan de app je foto's en video's opslaan op je eigen NAS.

## Foto's bekijken en opruimen

Open een foto of video en veeg:

- **Omhoog of omlaag:** naar de volgende of vorige foto.
- **Naar links:** verwijderen. De foto gaat naar de prullenbak van Android en je kunt dit ongeveer 5 seconden ongedaan maken. Gebruik je een NAS, dan verwijdert de app standaard alleen foto's die volgens de laatste controle al veilig op de NAS staan, en blijft de kopie op de NAS staan. Dat kun je wijzigen in de instellingen.
- **Naar rechts:** vergrendelen, zodat je de foto niet per ongeluk verwijdert.

Je kunt foto's ook delen. Dit alles werkt zonder NAS.

## Opslaan op je NAS

> **Let op:** dit is geen gegarandeerde of volledige back-up. Er is geen garantie dat elke foto of video goed op de NAS komt of goed terug te zetten is. Maak van belangrijke foto's en video's altijd ook een eigen, volledige back-up.

Wil je ook een kopie buiten je telefoon, dan zet de app foto's, video's en zelfgekozen mappen op een Synology NAS (getest met DSM 7). Eén richting (telefoon → NAS); de app verwijdert nooit automatisch een back-up op de NAS. Wel verplaatst ze eigen back-ups als je "map per app" wijzigt (lege oude mappen verdwijnen) en vervangt ze in gekozen mappen alleen de eigen oudere kopie van een gewijzigd bestand; anders blijven beide bewaard, met een naam als `report (1).pdf`.

- **Transport:** SFTP (DSM → Configuratiescherm → Bestandsservices → FTP → SFTP inschakelen).
- **Buiten huis:** via een eigen VPN (OpenVPN op DSM, WireGuard) of directe SFTP-poort; geen cloud nodig.
- **Geen cloud:** alles gaat rechtstreeks tussen telefoon en NAS; herkenning en labels gebeuren op de telefoon. Enige uitzondering: GitHub, voor de dagelijkse updatecontrole (uit te zetten) en als je zelf zoekt, een update installeert of een hulplink opent.
- **Terugzetten:** in het NAS-tabblad, met lang drukken op een foto of map of via een selectie (er is geen apart tabblad). Elke foto toont of het origineel op de telefoon staat, ontbreekt (verwijderd of in de prullenbak) of onbekend is. Bestanden die op de telefoon staan worden niet teruggezet; bij onbekende bestanden vraagt de app eerst toestemming, omdat terugzetten dan een dubbele kopie kan maken.
- **Database-back-up:** de app bewaart dagelijks een kopie van haar eigen database in `photomanager backup` onder de fotomap op de NAS (uit te zetten in de instellingen). Op een nieuwe telefoon kun je die terugzetten; bestaande back-ups worden nooit overschreven of verwijderd.
- **Instellingen-back-up:** standaard bewaart de app ook haar instellingen bij elke database-back-up (of los, hooguit één keer per dag, als de database-back-up uit staat). Daarin staan de verbindingsgegevens (NAS-adressen, poorten, gebruikersnaam) en NAS-mappen, nooit het wachtwoord. Terugzetten gebeurt alleen na jouw keuze per onderdeel; bij een ander NAS-account worden wachtwoord en hostsleutel gewist en er wordt niets vanzelf verbonden.
- **Waarschuwing bij de start:** bij de eerste start (en na een update die de tekst wijzigt) toont de app een waarschuwing over gegevensverlies. Pas na akkoord werkt de app; tot dan maakt ze geen verbinding met de NAS en starten backups en terugzetten op de achtergrond niet (lijsten om terug te zetten blijven bewaard). Bij "Ik ga niet akkoord" sluit de app. Het akkoord wordt per versie van de waarschuwing bewaard. De app is geen gegarandeerde of volledige standaardbackup: maak voor belangrijke foto's en video's altijd ook een onafhankelijke, volledige backup.
- **Taal:** in Instellingen kies je Nederlands of English. Standaard is de app Nederlands, ook op een Engelstalige telefoon. De keuze blijft bewaard na herstarten en geldt voor de schermen, meldingen en werk op de achtergrond, en bij een volgende start ook voor de waarschuwing. Foutteksten van de NAS of de verbinding blijven in hun oorspronkelijke taal.
- **Downloadpagina:** de bron staat in `docs/download/` (nog niet gepubliceerd). Pas na akkoord met dezelfde waarschuwing toont de pagina, met JavaScript, de link naar de officiële pagina met de nieuwste release.
- **App-updates (zonder app store):** de eerste officiële release is 0.1.0; daarna meldt de app nieuwe releases. Na akkoord met de waarschuwing zoekt de app één keer per dag bij GitHub (`api.github.com`) naar de nieuwste release van dit project; GitHub ziet daarbij het IP-adres van de telefoon. Dit staat standaard aan en is uit te zetten in Instellingen → App-updates, waar je ook zelf kunt zoeken en installeren. Een nieuwe versie wordt één keer gemeld (melding en venster); downloaden en installeren gebeurt alleen na "Installeren", en Android vraagt altijd om bevestiging. De app controleert de download (grootte, SHA-256 als GitHub die geeft, pakketnaam, versie, Android-versie en dezelfde ondertekeningssleutel) en installeert niet tijdens een backup, terugzetactie, verwijdering of database-import. Terwijl een installatie wacht, weigert de app een nieuwe verwijdering of database-import met een melding (er verandert niets; start die na de update opnieuw); backups en terugzetten op de achtergrond starten later vanzelf en een wachtende terugzetlijst blijft bewaard. Dit duurt tot Android de installatie niet meer open heeft (geen vaste tijd); de app meldt het als Android die open houdt. Na de installatie sluit Android de app; open die opnieuw. Een debug-/testversie kan niet worden bijgewerkt met een officiële release; de app verwijdert nooit zelf iets.
- **Modules:**
  - `backup-core` – platformonafhankelijke Kotlin/JVM-kern (SFTP, upload met hervatten en controle, indeling op de NAS, terugzetten). Herbruikbaar voor een latere desktopversie.
  - `app` – Android-app (Jetpack Compose): backup op de achtergrond, galerij, delen, verwijderen, terugzetten.

Zie [ROADMAP.md](ROADMAP.md) en [WAY_OF_WORKING.md](WAY_OF_WORKING.md).

## Installeren

Maak eerst een eigen, volledige back-up van je belangrijke foto's en video's. Daarna:

1. Download van de [releasepagina van Photo Manager](https://github.com/dewitweb/photo-manager/releases) precies het ene bestand `nas-backup-<versie>-<versiecode>.apk` (voor 0.2.0: `nas-backup-0.2.0-3.apk`).
2. Controleer de vingerafdruk van het certificaat, zie [Een gedownloade APK controleren](#een-gedownloade-apk-controleren). Is die anders, installeer de APK dan niet.
3. Android vraagt om toestemming om apps uit deze bron te installeren. Geef die toestemming alleen als de controle is geslaagd.

De app vereist Android 11 of nieuwer.

## Documentatie

- [**Functies en werkwijze**](docs/features.md) – Uitgebreide beschrijving van alle mogelijkheden (Engels).
- [**Handleiding stap voor stap**](docs/how-to.md) – Hoe NAS verbindingen, back-ups, herstellen en instellingen (Engels).

## Bouwen en testen

Vereist een volledige JDK 17+ (bijv. de JBR van Android Studio) en de Android SDK met platform 37.2.

```sh
export JAVA_HOME=/snap/android-studio/current/jbr   # of een andere JDK
./gradlew test                 # volledige regressiesuite (kern + app)
./gradlew :app:assembleDebug   # debug-APK
```

### Release ondertekenen en publiceren

`./gradlew test` en debug-builds hebben de sleutel niet nodig; `:app:assembleRelease` stopt met een duidelijke fout zolang die ontbreekt. De sleutel komt nooit in git (`.gitignore` sluit `keystore.properties`, `*.jks` en `*.keystore` uit). Geef de sleutel op via de omgevingsvariabelen `NAS_BACKUP_KEYSTORE_FILE`, `NAS_BACKUP_KEYSTORE_PASSWORD`, `NAS_BACKUP_KEY_ALIAS` en `NAS_BACKUP_KEY_PASSWORD`, of via een eigen `keystore.properties` in de projectmap met `storeFile`, `storePassword`, `keyAlias` en `keyPassword`.

- **Sleutel bewaren:** alle updates moeten met dezelfde sleutel ondertekend zijn; zonder die sleutel kan geen enkele geïnstalleerde app nog worden bijgewerkt. Bewaar het sleutelbestand en de wachtwoorden versleuteld op minstens twee plekken buiten deze computer (bijv. een wachtwoordmanager en een offline kopie), en nooit in de repository of op GitHub.
- **Release:** verhoog `versionCode` en `versionName`, bouw `:app:assembleRelease` en publiceer op GitHub een gewone release (geen concept, geen pre-release) met precies één bestand `nas-backup-<versionName>-<versionCode>.apk`. De app leest de versiecode uit die bestandsnaam en controleert die met de APK zelf.
- **Testversie (debug):** de debug-build is een aparte app, `io.github.dewitweb.nasbackup.debug`, met de naam Photo Manager TEST en een ander icoon. Die krijgt geen officiële updates; de release installeert ernaast en beide hebben eigen instellingen. Geef de testversie een eigen testmap op de NAS. In de testversie verplaatst het verwijderen van een foto de echte foto op de telefoon naar de prullenbak van Android; het is dezelfde foto die de officiële app toont.
- **Van debug naar release:** debug-builds met de naam Photo Manager (zonder TEST) hebben nog de officiële pakketnaam en zijn met een andere sleutel ondertekend. Maak eerst een databasebackup, verwijder die debug-versie zelf en installeer daarna de release. De app verwijdert nooit zelf iets.

### Een gedownloade APK controleren

Officiële releases zijn ondertekend met het certificaat met deze SHA-256-vingerafdruk:

```text
6B:0C:AD:1C:91:39:FD:35:4D:C5:73:65:46:3C:13:80:C9:3E:A6:A0:FA:84:BF:5E:F7:B5:7B:94:8A:2C:3C:7B
```

Controleer een APK met `apksigner` uit de Android SDK (build-tools):

```sh
apksigner verify --print-certs nas-backup-<versionName>-<versionCode>.apk
```

De SHA-256 van het certificaat moet gelijk zijn aan de vingerafdruk hierboven; `apksigner` toont die in kleine letters en zonder dubbele punten. Is die anders, installeer de APK dan niet.

## Handmatig testen zonder echte NAS

Start een lokale test-NAS (SFTP op poort 2222, gebruiker `nas`, wachtwoord `secret`):

```sh
./gradlew :backup-core:runTestNas
```

In de Android-emulator is die bereikbaar als `10.0.2.2:2222`. Bij de eerste verbinding toont de app de vingerafdruk; vergelijk die met de uitvoer van het commando. Bestanden komen in `backup-core/build/test-nas/root`.

## Licentie

Copyright (C) 2026 Wouter de Wit. Dit programma is vrije software: je mag het verspreiden en/of wijzigen onder de voorwaarden van de GNU General Public License, versie 3 of (naar keuze) een latere versie. Zie [LICENSE](LICENSE).
