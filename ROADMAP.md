# Roadmap

Doel: een Android-**backup**-app die foto's, video's en zelfgekozen mappen betrouwbaarder naar de Synology NAS (DSM 7) kopieert dan Synology Drive, met een ingebouwde galerij, lokaal ruimte vrijmaken en terugzetten. De kern (`backup-core`) blijft platformonafhankelijk zodat later een desktopversie kan volgen.

Werkwijze: zie [WAY_OF_WORKING.md](WAY_OF_WORKING.md).

## Uitgangspunten backup
- **Eén richting:** telefoon → NAS. Geen synchronisatie terug.
- **Verwijderen op de telefoon verwijdert niets op de NAS.**
- **De app wijzigt of verwijdert niets op de NAS**, behalve wanneer de gebruiker dat expliciet vanuit de galerij doet.
- **Eén kopie per bestand, geen versiegeschiedenis.**
  - Foto's/video's: zelfde naam met andere inhoud = andere foto → beide bewaren (`naam (1).jpg`).
  - Gekozen mappen: zelfde pad met nieuwe inhoud = nieuwere versie → vervangt de kopie op de NAS (veilig: eerst volledig geüpload en gecontroleerd, dan pas vervangen).
- **Indeling op de NAS:**
  - Foto's/video's: `<doelmap>/jaar/maand/bestand`.
  - Gekozen mappen: `<doelmap>/<mapnaam>/<zelfde structuur als op de telefoon>`.

## Fase 0 – Fundament ✅
- [x] Gradle-project met version catalog en `backup-core`-module
- [x] Privé GitHub-repository

## Fase 1 – Backup-kern (`backup-core`)
- [x] `PathPlanner`: doelmap `jaar/maand`, veilige bestandsnamen, naamconflicten (`naam (1).jpg`)
- [x] `RemoteFs`-interface + `SftpRemoteFs` (sshj), host-key pinning (SHA256-vingerafdruk, trust-on-first-use)
- [ ] Doelpad-strategieën: datum (foto/video) en gespiegelde mapstructuur (gekozen mappen)
- [ ] `UploadEngine`: upload naar `.part`, hervatten na onderbreking, prefix-controle bij hervatten, grootte- en SHA-256-controle, atomaire rename; overslaan als identieke inhoud al op de NAS staat; veilig vervangen bij gewijzigde bestanden in gekozen mappen
- [ ] `BackupRunner`: wachtrij verwerken, per-bestand foutisolatie, automatisch opnieuw verbinden met backoff, stoppen bij fatale fouten (wachtwoord, host key)
- [ ] `RestoreEngine`: bestand van de NAS terugzetten met hervatten en SHA-256-controle
- [ ] Integratietests tegen een embedded SFTP-server (Apache MINA SSHD)
- [ ] Regressietests: verbroken verbinding, corrupte `.part`, naamconflict, verkeerde host key

## Fase 2 – Android-basis (`app`)
- [ ] Projectopzet (Compose, minSdk 30), BouncyCastle-provider correct registreren
- [ ] Instellingen: host, poort, gebruiker, wachtwoord, doelmappen; verbindingstest en host key bevestigen
- [ ] Wachtwoord versleuteld opslaan via Android Keystore
- [ ] Bronnen: foto's/video's via MediaStore; extra mappen kiezen via de Android-mapkiezer (SAF)
- [ ] Room-database met back-upstatus per bestand (incl. SHA-256 en pad op de NAS)
- [ ] `BackupWorker` (WorkManager): periodiek + direct, voorwaarden (alleen wifi / alleen laden), voortgangsnotificatie
- [ ] Statusoverzicht: wachtend / bezig / klaar / mislukt, handmatig opnieuw proberen

## Fase 3 – Galerij
- [ ] Tijdlijn van lokale media met back-upstatus per item
- [ ] NAS-weergave: mappen `jaar/maand` bladeren
- [ ] Thumbnails van de NAS uit `@eaDir` (Synology), fallback naar zelf gegenereerde thumbnails met lokale cache
- [ ] Foto- en videoweergave op volledig scherm (lokaal en vanaf NAS)
- [ ] Foto's/video's op de NAS verwijderen vanuit de galerij (expliciet, met bevestiging; bij voorkeur naar `#recycle`)

## Fase 4 – Ruimte vrijmaken en terugzetten
- [ ] Lokaal ruimte vrijmaken voor bestanden die aantoonbaar veilig op de NAS staan (grootte + SHA-256)
- [ ] Terugzetten: losse bestanden of een hele maand/map van de NAS naar de telefoon
- [ ] Na terugzetten geen dubbele backup (herkend via SHA-256)

## Fase 5 – Buiten huis en robuustheid
- [ ] Handleiding Tailscale op DSM + telefoon
- [ ] Netwerkkeuze: LAN-adres thuis, Tailscale-adres onderweg (automatisch wisselen)
- [ ] Bandbreedte- en batterijbewuste instellingen; grote video's alleen op wifi
- [ ] Logboek/diagnose-scherm voor mislukte uploads

## Fase 6 – Desktop (later)
- [ ] Desktopclient (Linux/Windows) op basis van `backup-core`

## Bewuste keuzes
- **Backup, geen sync:** de NAS is de veilige kopie; de app haalt daar nooit automatisch iets weg.
- **Geen agent op de NAS:** een instap-NAS (weinig geheugen, geen Docker) is daar te beperkt voor; alle logica zit in de client.
- **SFTP i.p.v. WebDAV/File Station API:** ondersteunt schrijven op offset (hervatten) en rename; standaard beschikbaar in DSM.
- **Kotlin i.p.v. Rust-kern:** de app is I/O-gebonden; een aparte pure-Kotlin-module houdt de kern herbruikbaar zonder JNI-complexiteit.
