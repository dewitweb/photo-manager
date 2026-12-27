# nas-backup

Betrouwbare backup van een Android-telefoon naar een Synology NAS (getest met DSM 7): foto's, video's en zelfgekozen mappen. Eén richting (telefoon → NAS); de app verwijdert nooit automatisch iets op de NAS.

- **Transport:** SFTP (DSM → Configuratiescherm → Bestandsservices → FTP → SFTP inschakelen).
- **Buiten huis:** via een eigen VPN (OpenVPN op DSM, WireGuard) of directe SFTP-poort; geen cloud nodig.
- **Geen cloud:** alles gaat rechtstreeks tussen telefoon en NAS; herkenning en labels gebeuren op de telefoon.
- **Modules:**
  - `backup-core` – platformonafhankelijke Kotlin/JVM-kern (SFTP, upload met hervatten en controle, indeling op de NAS, terugzetten). Herbruikbaar voor een latere desktopversie.
  - `app` – Android-app (Jetpack Compose): backup op de achtergrond, galerij, ruimte vrijmaken, terugzetten.

Zie [ROADMAP.md](ROADMAP.md) en [WAY_OF_WORKING.md](WAY_OF_WORKING.md).

## Bouwen en testen

```sh
./gradlew test
```
