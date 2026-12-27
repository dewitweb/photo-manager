# nas-sync

Betrouwbare foto/video-backup van Android naar een Synology NAS (getest met DSM 7).

- **Transport:** SFTP (DSM → Configuratiescherm → Bestandsservices → FTP → SFTP inschakelen).
- **Buiten huis:** Tailscale-pakket op de NAS en de telefoon; geen poorten openzetten.
- **Modules:**
  - `sync-core` – platformonafhankelijke Kotlin/JVM-kern (SFTP, upload met hervatten, sortering, duplicaten). Herbruikbaar voor een latere desktopversie.
  - `app` – Android-app (Jetpack Compose): backup op de achtergrond, galerij, opruimen.

## Bouwen en testen

```sh
./gradlew test
```
