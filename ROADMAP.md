# Roadmap

Doel: een Android-app die foto's en video's betrouwbaarder naar de Synology NAS (DSM 7) back-upt dan Synology Drive, met een ingebouwde galerij en opruimfuncties. De kern (`sync-core`) blijft platformonafhankelijk zodat later een desktopversie kan volgen.

Werkwijze per stap: elke unit krijgt tests, na elke wijziging draait de volledige regressiesuite (`./gradlew test`), en elke afgeronde stap is een aparte commit. Android- en core-wijzigingen worden apart gecommit.

## Fase 0 – Fundament ✅
- [x] Gradle-project met version catalog en `sync-core`-module
- [x] Privé GitHub-repository

## Fase 1 – Sync-kern (`sync-core`)
- [ ] `PathPlanner`: doelmap `jaar/maand`, veilige bestandsnamen, naamconflicten (`naam (1).jpg`)
- [ ] `RemoteFs`-interface + `SftpRemoteFs` (sshj), host-key pinning (SHA256-vingerafdruk, trust-on-first-use)
- [ ] `UploadEngine`: upload naar `.part`, hervatten na onderbreking, prefix-controle bij hervatten, grootte-controle, atomaire rename, SHA-256 van de inhoud
- [ ] `BackupRunner`: wachtrij verwerken, per-bestand foutisolatie, automatisch opnieuw verbinden met backoff
- [ ] Integratietests tegen een embedded SFTP-server (Apache MINA SSHD)
- [ ] Regressietests: verbroken verbinding, corrupte `.part`, naamconflict, verkeerde host key

## Fase 2 – Android-basis (`app`)
- [ ] Projectopzet (Compose, minSdk 30), BouncyCastle-provider correct registreren
- [ ] Instellingen: host, poort, gebruiker, wachtwoord/sleutel, doelmap; verbindingstest en host key bevestigen
- [ ] Wachtwoord versleuteld opslaan via Android Keystore
- [ ] MediaStore-scan van foto's/video's → Room-database met status per bestand
- [ ] `BackupWorker` (WorkManager): periodiek + direct, voorwaarden (alleen wifi / alleen laden), voortgangsnotificatie
- [ ] Statusoverzicht: wachtend / bezig / klaar / mislukt, handmatig opnieuw proberen

## Fase 3 – Galerij
- [ ] Tijdlijn van lokale media met back-upstatus per item
- [ ] NAS-weergave: mappen `jaar/maand` bladeren
- [ ] Thumbnails van de NAS uit `@eaDir` (Synology), fallback naar zelf gegenereerde thumbnails met lokale cache
- [ ] Foto- en videoweergave op volledig scherm (lokaal en vanaf NAS)

## Fase 4 – Opruimen
- [ ] Lokaal ruimte vrijmaken voor bestanden die aantoonbaar veilig op de NAS staan
- [ ] Foto's/video's op de NAS verwijderen vanuit de galerij (met bevestiging; bij voorkeur naar `#recycle`)
- [ ] Duplicaten op de NAS opsporen (eerst op grootte, dan op SHA-256) en opruimen
- [ ] Bestaande losse bestanden op de NAS automatisch in `jaar/maand` sorteren

## Fase 5 – Buiten huis en robuustheid
- [ ] Handleiding Tailscale op DSM + telefoon
- [ ] Netwerkkeuze: LAN-adres thuis, Tailscale-adres onderweg (automatisch wisselen)
- [ ] Bandbreedte- en batterijbewuste instellingen; grote video's alleen op wifi
- [ ] Logboek/diagnose-scherm voor mislukte uploads

## Fase 6 – Desktop (later)
- [ ] Desktopclient (Linux/Windows) op basis van `sync-core`
- [ ] Map-synchronisatie naast foto-backup

## Bewuste keuzes
- **Geen agent op de NAS:** een instap-NAS (weinig geheugen, geen Docker) is daar te beperkt voor; alle logica zit in de client.
- **SFTP i.p.v. WebDAV/File Station API:** ondersteunt schrijven op offset (hervatten) en rename; standaard beschikbaar in DSM.
- **Kotlin i.p.v. Rust-kern:** de app is I/O-gebonden; een aparte pure-Kotlin-module houdt de kern herbruikbaar zonder JNI-complexiteit.
