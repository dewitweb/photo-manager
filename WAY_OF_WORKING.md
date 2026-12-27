# Way of working

Afspraken voor iedereen (mens of AI-assistent) die aan dit project werkt.

## Code best practices
- **Kleine, gerichte units:** één verantwoordelijkheid per klasse; pure logica gescheiden van I/O, zodat die goed te testen is.
- **Platformscheiding:** `backup-core` is pure Kotlin/JVM en bevat geen Android-code. Android-specifieke code hoort alleen in `app`. Zo blijft de kern herbruikbaar voor een desktopclient.
- **Afhankelijkheden via interfaces** (bijv. `RemoteFs`, `StateStore`), zodat implementaties in tests vervangen kunnen worden.
- **Veiligheid:** geen wachtwoorden of sleutels in code, logs of Git. Wachtwoorden op Android versleuteld via de Keystore. Host key van de NAS altijd controleren.
- **Geen cloud:** geen dependencies of diensten die gegevens naar derden sturen (analytics, crashrapportage, Firebase, ML Kit, online geocoding). Modellen en referentiedata worden met de app meegeleverd.
- **Gegevensintegriteit gaat voor snelheid:** nooit lokaal verwijderen zonder bewijs (grootte + SHA-256) dat de kopie op de NAS compleet is. De app verwijdert of overschrijft op de NAS niets automatisch; alleen expliciet door de gebruiker, of het veilig vervangen van een nieuwere versie uit een gekozen map.
- **Duidelijke fouten:** fouten per bestand isoleren, zodat één mislukt bestand de rest van de backup niet stopt.
- Versies van dependencies staan centraal in `gradle/libs.versions.toml`.
- Alleen commentaar waar de code toelichting nodig heeft.

## Testen
- **Elke unit krijgt tests.** Een unit is pas af als de tests geschreven zijn en slagen.
- **Regressietests:** elke opgeloste bug krijgt een test die zonder de fix faalt. Gevoelig sync-gedrag (verbroken verbinding, hervatten, corrupte `.part`, naamconflicten, verkeerde host key) wordt expliciet afgedekt.
- **Na elke wijziging de volledige regressiesuite draaien**, niet alleen de nieuwe tests:
  ```sh
  ./gradlew test
  ```
  Zodra de Android-module er is, hoort daar ook de Android-unit-testsuite bij.
- Netwerktests draaien tegen een embedded SFTP-server (Apache MINA SSHD), niet tegen de echte NAS, zodat ze herhaalbaar zijn.
- Tests zijn gericht op gedrag; geen tests die alleen constanten, getters of framework-gedrag controleren.

## Committen
- **Na elke relevante wijziging een aparte commit**, pas nadat de volledige testsuite slaagt.
- Eén logische wijziging per commit; Android-wijzigingen en `backup-core`-wijzigingen worden apart gecommit.
- Commitberichten in het Engels, gebiedende wijs, korte titel (bijv. `Add PathPlanner for year/month target paths`).
- Geen gegenereerde bestanden, `local.properties` of geheimen committen.
- Na afronding van een roadmap-item wordt het afgevinkt in [ROADMAP.md](ROADMAP.md).

## Definition of done
1. Code geschreven volgens bovenstaande best practices.
2. Tests voor de unit (en regressietests waar van toepassing) toegevoegd.
3. `./gradlew test` slaagt volledig.
4. Wijziging gereviewd.
5. Aparte commit gemaakt en gepusht.
