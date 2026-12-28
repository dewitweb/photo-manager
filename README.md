# Photo Manager

Betrouwbare backup van een Android-telefoon naar een Synology NAS (getest met DSM 7): foto's, video's en zelfgekozen mappen. Eén richting (telefoon → NAS); de app verwijdert nooit automatisch iets op de NAS.

- **Transport:** SFTP (DSM → Configuratiescherm → Bestandsservices → FTP → SFTP inschakelen).
- **Buiten huis:** via een eigen VPN (OpenVPN op DSM, WireGuard) of directe SFTP-poort; geen cloud nodig.
- **Geen cloud:** alles gaat rechtstreeks tussen telefoon en NAS; herkenning en labels gebeuren op de telefoon.
- **Terugzetten:** in het NAS-tabblad, met lang drukken op een foto of map of via een selectie (er is geen apart tabblad). Elke foto toont of het origineel op de telefoon staat, ontbreekt (verwijderd of in de prullenbak) of onbekend is. Bestanden die op de telefoon staan worden niet teruggezet; bij onbekende bestanden vraagt de app eerst toestemming, omdat terugzetten dan een dubbele kopie kan maken.
- **Database-back-up:** de app bewaart dagelijks een kopie van haar eigen database in `photomanager backup` onder de fotomap op de NAS (uit te zetten in de instellingen). Op een nieuwe telefoon kun je die terugzetten; bestaande back-ups worden nooit overschreven of verwijderd.
- **Waarschuwing bij de start:** bij de eerste start (en na een update die de tekst wijzigt) toont de app een waarschuwing over gegevensverlies. Pas na akkoord werkt de app; tot dan maakt ze geen verbinding met de NAS en starten backups en terugzetten op de achtergrond niet (lijsten om terug te zetten blijven bewaard). Bij "Ik ga niet akkoord" sluit de app. Het akkoord wordt per versie van de waarschuwing bewaard. De app is geen gegarandeerde of volledige standaardbackup: maak voor belangrijke foto's en video's altijd ook een onafhankelijke, volledige backup.
- **Taal:** in Instellingen kies je Nederlands of English. Standaard is de app Nederlands, ook op een Engelstalige telefoon. De keuze blijft bewaard na herstarten en geldt voor de schermen, meldingen en werk op de achtergrond, en bij een volgende start ook voor de waarschuwing. Foutteksten van de NAS of de verbinding blijven in hun oorspronkelijke taal.
- **Downloadpagina:** de bron staat in `docs/download/` (nog niet gepubliceerd). Pas na akkoord met dezelfde waarschuwing toont de pagina, met JavaScript, de link naar de releasepagina; er is nog geen release.
- **Modules:**
  - `backup-core` – platformonafhankelijke Kotlin/JVM-kern (SFTP, upload met hervatten en controle, indeling op de NAS, terugzetten). Herbruikbaar voor een latere desktopversie.
  - `app` – Android-app (Jetpack Compose): backup op de achtergrond, galerij, ruimte vrijmaken, terugzetten.

Zie [ROADMAP.md](ROADMAP.md) en [WAY_OF_WORKING.md](WAY_OF_WORKING.md).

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

## Handmatig testen zonder echte NAS

Start een lokale test-NAS (SFTP op poort 2222, gebruiker `nas`, wachtwoord `secret`):

```sh
./gradlew :backup-core:runTestNas
```

In de Android-emulator is die bereikbaar als `10.0.2.2:2222`. Bij de eerste verbinding toont de app de vingerafdruk; vergelijk die met de uitvoer van het commando. Bestanden komen in `backup-core/build/test-nas/root`.

## Licentie

Copyright (C) 2026 Wouter de Wit. Dit programma is vrije software: je mag het verspreiden en/of wijzigen onder de voorwaarden van de GNU General Public License, versie 3 of (naar keuze) een latere versie. Zie [LICENSE](LICENSE).
