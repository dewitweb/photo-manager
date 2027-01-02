# Roadmap

Doel: een Android-**backup**-app die foto's, video's en zelfgekozen mappen betrouwbaarder naar de Synology NAS (DSM 7) kopieert dan Synology Drive, met een ingebouwde galerij, lokaal ruimte vrijmaken en terugzetten. De kern (`backup-core`) blijft platformonafhankelijk zodat later een desktopversie kan volgen.

Werkwijze: zie [WAY_OF_WORKING.md](WAY_OF_WORKING.md).

## Uitgangspunten backup
- **Eén richting:** telefoon → NAS. Geen synchronisatie terug.
- **Verwijderen op de telefoon verwijdert niets op de NAS.**
- **De app wijzigt of verwijdert niets op de NAS**, behalve wanneer de gebruiker dat expliciet vanuit de galerij doet. Uitzondering: na een wijziging van de indeling (map per app aan/uit) verplaatst de app eigen back-ups binnen de fotomap naar de nieuwe indeling, zonder iets te overschrijven, en ruimt de lege oude mappen op.
- **Eén kopie per bestand, geen versiegeschiedenis.**
  - Foto's/video's: zelfde naam met andere inhoud = andere foto → beide bewaren (`naam (1).jpg`).
  - Gekozen mappen: een gewijzigd bestand vervangt alleen zijn eigen, bewezen oudere kopie op de NAS (veilig: eerst volledig geüpload en gecontroleerd, dan pas vervangen); anders blijven beide bewaard.
- **Geen cloud, tenzij je daar zelf voor kiest:** standaard gaan alle gegevens rechtstreeks van telefoon naar NAS. Een clouddienst als back-updoel (fase 8) is altijd een bewuste keuze van de gebruiker en staat standaard uit. Geen analytics, crashrapportage of Google-diensten (geen ML Kit, Firebase of online geocoder); herkenningsmodellen en plaatsgegevens zitten in de app zelf.
- **Indeling op de NAS:**
  - Foto's/video's: `<doelmap>/<app>/jaar/maand/bestand` (map per app, bijv. `Camera`, `WhatsApp`, `Screenshots`; uit te zetten → `<doelmap>/jaar/maand/bestand`).
  - Gekozen mappen: `<doelmap>/<mapnaam>/<zelfde structuur als op de telefoon>`.

## Fase 0 – Fundament ✅
- [x] Gradle-project met version catalog en `backup-core`-module
- [x] Privé GitHub-repository

## Fase 1 – Backup-kern (`backup-core`) ✅
- [x] `PathPlanner`: doelmap `jaar/maand`, veilige bestandsnamen, naamconflicten (`naam (1).jpg`)
- [x] `RemoteFs`-interface + `SftpRemoteFs` (sshj), host-key pinning (SHA256-vingerafdruk, trust-on-first-use)
- [x] Doelpad-strategieën: datum (foto/video) en gespiegelde mapstructuur (gekozen mappen)
- [x] `UploadEngine`: upload naar `.part`, hervatten na onderbreking, prefix-controle bij hervatten, grootte- en SHA-256-controle, atomaire rename; overslaan als identieke inhoud al op de NAS staat; veilig vervangen bij gewijzigde bestanden in gekozen mappen
- [x] `BackupRunner`: wachtrij verwerken, per-bestand foutisolatie, automatisch opnieuw verbinden met backoff, stoppen bij fatale fouten (wachtwoord, host key)
- [x] `RestoreEngine`: bestand van de NAS terugzetten met hervatten en SHA-256-controle
- [x] Integratietests tegen een embedded SFTP-server (Apache MINA SSHD)
- [x] Regressietests: verbroken verbinding, corrupte `.part`, naamconflict, verkeerde host key

## Fase 2 – Android-basis (`app`) ✅
- [x] Projectopzet (Compose, minSdk 30), BouncyCastle-provider correct registreren
- [x] Instellingen: host, poort, gebruiker, wachtwoord, doelmappen; verbindingstest en host key bevestigen
- [x] Wachtwoord versleuteld opslaan via Android Keystore
- [x] Bronnen: foto's/video's via MediaStore; extra mappen kiezen via de Android-mapkiezer (SAF)
- [x] Room-database met back-upstatus per bestand (incl. SHA-256 en pad op de NAS)
- [x] `BackupWorker` (WorkManager): periodiek + direct, voorwaarden (alleen wifi / alleen laden), voortgangsnotificatie
- [x] Statusoverzicht: wachtend / bezig / klaar / mislukt, handmatig opnieuw proberen
- [x] Map per app vóór jaar/maand (instelbaar); bestaande back-ups verplaatsen naar de nieuwe indeling
- [x] "NAS controleren": bestanden die van de NAS verwijderd zijn vinden (opnieuw back-uppen na keuze van de gebruiker)
- [x] Bestanden die een andere app van de telefoon of de NAS verwijdert: direct één melding met OK; terugzetten of opnieuw back-uppen alleen na keuze van de gebruiker. Een onvolledige scan of een onbereikbare NAS telt nooit als verwijderd
- [x] Database-back-up (standaard aan): na een geslaagde back-up hooguit eens per dag en met "Nu op de NAS bewaren" een gecontroleerde kopie (`VACUUM INTO`, zonder telefoon-URI's, wachtwoorden of sleutels) in `<fotomap>/photomanager backup` op de NAS; oude versies blijven altijd staan. Bij de eerste verbinding met een NAS met back-ups wacht de upload op de keuze terugzetten of niet; terugzetten voegt toe aan de huidige database en koppelt alleen op inhoud (SHA-256), uitsluitingen blijven gelden en terugzetten of opnieuw back-uppen wordt alleen aangeboden
- [x] Test op echte telefoon met een Synology NAS (Fairphone 5: eerste back-up, geen dubbele upload, map per app, NAS controleren, wifi-onderbreking)

## Fase 3 – Galerij
- [x] Tijdlijn van lokale media met back-upstatus per item
- [x] Instellingen: mappen, bron-apps en losse foto's daarbinnen uitsluiten van de app; keuzes bewaren na herstart, zonder bestanden op telefoon of NAS te verwijderen
- [x] Melden als de NAS-kopie van een uitgesloten foto is verdwenen, met de foto te openen vanuit de melding
- [x] NAS-weergave: mappen `jaar/maand` bladeren
- [x] Thumbnails van de NAS uit `@eaDir` (Synology), fallback naar zelf gegenereerde thumbnails met lokale cache
- [x] Foto- en videoweergave op volledig scherm (lokaal en vanaf NAS)
- [x] Foto op volledig scherm in- en uitzoomen (twee vingers, dubbeltikken, slepen), telefoon en NAS
- [x] Foto's/video's op de NAS verwijderen vanuit de galerij (expliciet, met bevestiging). De app verplaatst zelf niets naar `#recycle`: dat doet DSM als de prullenbak aan staat; de vraag vóór het verwijderen toont of er een prullenbakmap is
- [ ] Delen via apps op de telefoon (Android-deelmenu): één of meer foto's/video's, vanaf de telefoon én vanaf de NAS (NAS-bestand eerst tijdelijk naar de telefoon, gedeeld via een tijdelijke link die na het delen vervalt)

## Fase 4 – Ruimte vrijmaken en terugzetten
- [ ] Lokaal ruimte vrijmaken voor bestanden die aantoonbaar veilig op de NAS staan (grootte + SHA-256)
- [x] Terugzetten: losse bestanden, een selectie of een hele map vanuit het NAS-tabblad naar de telefoon (geen apart tabblad)
- [x] NAS-foto's tonen of het origineel op de telefoon staat, ontbreekt of onbekend is; wat op de telefoon staat wordt niet teruggezet, onbekend alleen na toestemming
- [x] Na terugzetten geen dubbele backup (herkend via SHA-256)

## Fase 5 – Labels en zoeken (volledig op de telefoon)
- [ ] Automatische labels uit bestaande metadata: datum, camera, plaats (GPS → plaatsnaam via offline plaatsenlijst, bijv. GeoNames)
- [ ] Handmatige labels en waardering (sterren)
- [ ] Labels opslaan in de app-database (snel zoeken) én als XMP-sidecar naast de foto op de NAS (origineel blijft onaangeroerd)
- [ ] Onderwerpherkenning met een in de app meegeleverd TensorFlow Lite/LiteRT-model (hond, strand, document, …)
- [ ] Zoeken en filteren op labels, plaats, datum en persoon
- [ ] Personen (standaard uit, apart aan te zetten): gezichtsdetectie + gezichtsafdrukken op de telefoon, groeperen, eenmalig naam geven, correcties; namen als XMP "personen in beeld"; alles per persoon of in één keer te wissen
- [ ] Indexeren alleen tijdens laden en op wifi
- [ ] Later: zoeken in gewone taal (CLIP-achtig model op de telefoon)

## Fase 6 – Buiten huis en robuustheid
- [x] Meerdere verbindingsadressen per NAS, op volgorde geprobeerd (bijv. eerst thuis-IP, dan extern adres) met korte time-out
- [ ] Ondersteunde manieren voor buiten huis, elk met handleiding (geen cloud):
  - [ ] VPN Server-pakket op DSM (OpenVPN) + poort doorsturen op de router; telefoon via OpenVPN-app
  - [ ] WireGuard op een router die dat ondersteunt of op een apart apparaat; telefoon via WireGuard-app
  - [ ] SFTP-poort direct doorsturen (niet-standaard poort, sterk wachtwoord of SSH-sleutel, DSM automatisch blokkeren aanzetten)
  - [ ] Optioneel: Tailscale/Headscale voor wie dat toch wil (Tailscale gebruikt een coördinatieserver in de cloud)
- [ ] VPN-controle: buiten het thuisnetwerk alleen back-uppen als er een VPN actief is (van welke VPN-app dan ook), anders wachten met een melding; handleiding voor "Altijd-aan VPN" in Android
- [ ] Later, optioneel: WireGuard ingebouwd in de app (geen extra VPN-app nodig), alleen met een WireGuard-server op een ander apparaat (DSM heeft geen WireGuard-server; OpenVPN inbouwen afgewezen vanwege omvang en GPL)
- [ ] Extern adres via vast IP of DDNS (DDNS-dienst ziet alleen het IP-adres, geen data)
- [ ] Inloggen met SSH-sleutel als alternatief voor wachtwoord
- [ ] Bandbreedte- en batterijbewuste instellingen; grote video's alleen op wifi
- [ ] Logboek/diagnose-scherm voor mislukte uploads

## Fase 7 – Desktop (later)
- [ ] Desktopclient (Linux/Windows) op basis van `backup-core`

## Fase 8 – Alternatieve back-updoelen in de cloud (optioneel)
- [ ] Back-updoel kiezen per installatie: NAS (standaard) of een clouddienst in plaats van de NAS; standaard uit
- [ ] Doel-abstractie in `backup-core`, zodat upload, hervatten, SHA-256-controle en dedupe voor elk doel hetzelfde werken
- [ ] OneDrive (Microsoft Graph API, upload-sessies met hervatten)
- [ ] Dropbox (Dropbox API, upload-sessies met hervatten)
- [ ] pCloud (pCloud API)
- [ ] Google Photos (Library API): alleen uploaden; sinds 2025 ziet een app alleen de foto's die hij zelf heeft geüpload, dus geen volledige galerij of terugzetten van andere foto's
- [ ] Optionele versleuteling vóór upload (de clouddienst kan de foto's dan niet bekijken), met de mogelijkheid de sleutel op te slaan in een wachtwoordmanager (bijv. Bitwarden of KeePass); zonder sleutel geen herstel
- [ ] Inloggen per dienst via OAuth in de browser; tokens versleuteld opgeslagen via de Android Keystore

## Fase 9 – Publiceren via F-Droid (eerste release zodra verwijderen veilig is)
**Volgorde:** de eerste release (0.1.0) komt vóór het uitsluiten van mappen, apps en foto's (fase 3) en het vrijmaken van ruimte (fase 4). Eerst nodig: veilig verwijderen op telefoon en NAS, kloppende documentatie, changelog en een ondertekende build die op een echte telefoon is getest. IzzyOnDroid en F-Droid volgen na de eerste release.

- [x] Open-source-licentie kiezen: GPL-3.0-or-later (`LICENSE` toegevoegd, copyright-kopteksten in de broncode)
- [x] Git-geschiedenis controleren op geheimen en persoonlijke gegevens; repository openbaar maken
- [x] Release-versies: `versionCode`/`versionName` per release, Git-tags, changelog
- [x] App-updates zonder app store (code): dagelijkse controle van de nieuwste GitHub-release (standaard aan, uit te zetten), melding en venster, downloaden en installeren alleen na akkoord, controle van pakket, versie en ondertekeningssleutel, geen installatie tijdens backup, terugzetten, verwijderen of database-import
- [x] Eerste release (0.1.0, 29-12-2026) publiceren op GitHub (één APK `nas-backup-<versionName>-<versionCode>.apk`)
- [ ] Downloadpagina publiceren
- [x] Versie 0.1.1 (30-12-2026):
  - [x] Na een andere NAS-map back-ups buiten de ingestelde map niet meer als "Veilig op de NAS" tellen, bij de NAS-controle melden en bij de volgende back-up automatisch naar de ingestelde map kopiëren
  - [x] Bij database terugzetten tonen dat op een lopende back-up wordt gewacht, en een back-up naar de oude map stoppen als de NAS-map wijzigt
  - [x] Vergrendeling altijd samen met de back-upregel verplaatsen bij het terugzetten van een foto, en behouden bij identieke foto's
  - [x] Foutmelding bij database terugzetten alleen "niets gewijzigd" laten zeggen als dat klopt
  - [x] Testversie een eigen naam en logo geven, naast de officiële versie te installeren
  - [x] Bij extra mappen zonder NAS-map het veld "Map voor gekozen mappen" noemen in de foutmelding en dat veld als fout markeren
  - [x] Een nieuw, hernoemd of gewijzigd bestand uit een extra map mag nooit de NAS-kopie van een ander bestand vervangen, ook niet na een kopie met "(1)" in de naam
  - [x] Instellingen: eigen pagina "Back-upvoorwaarden" (wifi, opladen)
  - [x] Instellingen: eigen pagina "App-gegevens" (database en instellingen bewaren en terugzetten)
  - [x] Publiceren op GitHub (`nas-backup-0.1.1-2.apk`)
- [x] Versie 0.2.0 (02-01-2027):
  - [x] Scherm Uitsluitingen in de instellingen: foto's en video's uitsluiten per app, per map of één voor één
  - [x] Uitgesloten foto's waarvan de NAS-kopie is verdwenen in een aparte groep tonen, zonder ze vanzelf opnieuw te back-uppen
  - [x] Foto op volledig scherm in- en uitzoomen en slepen; een melding als een foto niet kan worden geopend
  - [x] "Nu back-uppen" vraagt eerst of ontbrekende bestanden ook opnieuw geback-upt moeten worden
  - [x] "Opnieuw back-uppen" zet geen bestanden in de wachtrij die niet gekopieerd worden, en zegt waarom
  - [x] "Ontbrekende bestanden" in plaats van "Verwijderd door een andere app"
  - [x] Bestanden die van telefoon en NAS verdwenen zijn, verdwijnen na OK uit de lijst; de NAS-controle telt ze apart
  - [x] Oplossingen voor rotatie, Terug, Bewaren bij de verschillen, de melding na verwijderen, terugzetten op Android 13 en lager, miniaturen op Android 11 en 12, de verbindingstest en de updatecontrole
  - [x] Publiceren op GitHub (`nas-backup-0.2.0-3.apk`)
- [x] Versie 0.2.1 (02-01-2027):
  - [x] Nieuwe foto's en video's verschijnen op de NAS-tab na een back-up en na Vernieuwen
  - [x] De NAS vanzelf controleren kort na het verwijderen van foto's of video's
  - [x] Het resultaat van elke volledige NAS-controle op de Status-tab tonen, met het tijdstip waarop die eindigde
  - [x] Het verwijderen van de laatste NAS-kopie wacht tot 30 seconden op het einde van een NAS-controle
  - [x] Publiceren op GitHub (`nas-backup-0.2.1-4.apk`)
- [ ] Later: na de overstap naar een andere NAS met dezelfde mapnaam bestanden pas na een NAS-controle als "Veilig op de NAS" tellen
- [ ] Later: in extra mappen de oude NAS-kopie bewaren als een nieuw of gewijzigd bestand vóór de volgende back-up de naam van een verwijderd bestand krijgt
- [ ] Later: vergrendeling behouden als een nog niet geback-upte foto een nieuw MediaStore-ID krijgt, en bij "toch back-uppen" van een niet-herkende uitsluiting
- [ ] Later: uitsluiting van een losse foto meenemen als die foto vanaf de NAS wordt teruggezet
- [x] Release-build ondertekenen (build leest de sleutel uit omgevingsvariabelen of een niet-gedeelde `keystore.properties`)
- [ ] Bouwen vanaf de broncode zonder vooraf gebouwde binaire bestanden (bij voorkeur reproduceerbaar)
- [ ] Fastlane-metadata: beschrijving (NL/EN), schermafbeeldingen, pictogram, changelogs
- [ ] Eerst via IzzyOnDroid (APK uit GitHub Releases) of een eigen F-Droid-bron (bijv. GitHub Pages)
- [ ] Daarna aanmelden bij de officiële F-Droid (merge request in fdroiddata; F-Droid bouwt en ondertekent zelf)

## Na 0.2.0: prullenbak op de NAS
Verwijderen van een foto of video van de NAS wordt verplaatsen naar een verborgen prullenbakmap in de eigen back-upmap. Standaard aan, 60 dagen bewaren.
- [x] Ontwerp vastgelegd en gecontroleerd in [Prullenbak op de NAS](docs/nas-trash-design.md)
- [x] Akkoord van de gebruiker op het ontwerp
- [ ] `backup-core`: verplaatsen, nakijken, terugzetten en verwijderen van één bestand, zonder overschrijven en zonder terugval naar direct verwijderen
- [ ] Hernoemen via SFTP getest op OpenMediaVault en Synology, voordat de stappen in `app` beginnen
- [ ] `app`: administratie met databasemigratie, aansluiting op het verwijderen en de wachtrij, en automatisch opruimen van alleen de eigen, gecontroleerde bestanden
- [ ] Schermen: schakelaar en aantal dagen in de instellingen, prullenbak bekijken, terugzetten en permanent verwijderen, aangepaste vragen bij verwijderen
- [ ] Documentatie: functies, handleiding en changelog (Nederlands en Engels)
- [ ] Test op een telefoon met een testmap op de NAS

## Bestandsnaam van de release
De app zoekt een update op de exacte naam `nas-backup-<versie>-<versiecode>.apk`. Daarom gaat hernoemen in twee releases. De pakketnaam `io.github.dewitweb.nasbackup` blijft gelijk, anders werken updates niet meer.
- [x] Release 1 (0.2.0): de updatecontrole herkent ook `photo-manager-<versie>-<versiecode>.apk`; het bestand heet nog `nas-backup-...`
- [ ] Release 2, pas als alle telefoons release 1 hebben: publiceren als `photo-manager-...` en README en downloadpagina aanpassen

## Later: delen met het gezin (optioneel)
- [x] Ontwerp vastgelegd en gecontroleerd in [Foto's delen met het gezin](docs/family-share-design.md)
- [ ] Kopie van gekozen foto's in een gedeelde map op de NAS, per dag (`jaar/jaarmaanddag omschrijving`)

## Later: koppeling met Noodle Gallery (optioneel)
- [x] Het ontwerp en de veiligheidsgrenzen vastgelegd in [Koppeling met Noodle Gallery](docs/noodle-gallery-integration.md)
- [ ] API en authenticatie van [Noodle Gallery](https://github.com/open-noodle/gallery) vastleggen
- [ ] Alleen-lezen verbinding met Gallery als optionele servergalerij implementeren
- [ ] Directe Gallery-upload toevoegen naast de bestaande SFTP/NAS-back-up
- [ ] Meerdere bestemmingen ondersteunen, met aparte status, verificatie en verwijderregels
- [ ] Migratie, compatibiliteit en licentiegrenzen valideren voor een eventuele publicatie

## Bewuste keuzes
- **Backup, geen sync:** de NAS is de veilige kopie; de app haalt daar nooit automatisch iets weg.
- **Geen agent op de NAS:** een instap-NAS (weinig geheugen, geen Docker) is daar te beperkt voor; alle logica zit in de client.
- **Geen Tailscale als standaard:** de coördinatieserver van Tailscale is een clouddienst; de app werkt met elke VPN of een directe verbinding.
- **SFTP i.p.v. WebDAV/File Station API:** ondersteunt schrijven op offset (hervatten) en rename; standaard beschikbaar in DSM.
- **Kotlin i.p.v. Rust-kern:** de app is I/O-gebonden; een aparte pure-Kotlin-module houdt de kern herbruikbaar zonder JNI-complexiteit.
