# Way of working

Afspraken voor iedereen (mens of AI-assistent) die aan dit project werkt.

## AI-supervisor en subworkers
- **Supervisor:** Opus 5.6 met standaard effort. De supervisor plant, delegeert en verifieert, maar schrijft geen code, tekst of configuratie en voert geen builds uit. De supervisor is verantwoordelijk voor het werk van de subworkers.
- **Taken klein maken:** de supervisor splitst werk eerst op in kleine, afgebakende taken en geeft die elk aan een Haiku-worker. Elke taak heeft één doel, een lijst met de benodigde bestanden en een duidelijk klaar-criterium. Houd de context per worker ruim onder 100.000 tokens; daarboven is Haiku vijf keer zo duur.
- **Implementatieworkers:** Haiku is de standaard. Opus 5.6 met standaard effort alleen voor complexe taken die niet veilig op te splitsen zijn, zoals concurrency, gegevensintegriteit, database-migraties, platform-API's en wijzigingen over veel bestanden.
- **Reviewers en mechanische controles:** Opus 5.6 met standaard effort.
- **Technische reviewers:** Opus 5.6 met extra/max effort, afhankelijk van de complexiteit. Alleen voor ontwerpcontrole en kritische review van resultaten die slagen of bijna slagen. Geef alleen korte samenvattingsbestanden, geen webtoegang, en vraag een vast antwoordformaat van maximaal 300 woorden.
- **Modelkeuze:** stel bij elke subagent-aanroep het model expliciet in volgens deze rollen. De assistent kiest niet zelfstandig een ander model.
- **Eerst plannen:** de supervisor noemt alle benodigde bestanden. De worker leest die in een ronde voordat hij iets wijzigt.
- **Uitvoering:** subworkers doen alle edits en draaien daarna de tests eenmaal voor de complete wijziging. Bij noodzakelijke herstelwijzigingen volgt opnieuw de vereiste testcontrole.
- **Review na wijzigingen:** start na elke afgeronde bestandswijziging een aparte reviewer met minimale context en een frisse blik, voordat de wijziging wordt afgerond.
- **Ontwerpcontrole vooraf:** laat bij fixes aan concurrency, timeouts of gegevensintegriteit eerst een technische reviewer het ontwerp controleren, voordat de worker implementeert.
- **Gerichte edits:** behoud de bestaande structuur en het regelpatroon van een bestand. Wijzig alleen de inhoud die de taak vereist.
- **Wachtrij:** houd alle taken bij als todos. Voeg nieuwe verzoeken en correcties achteraan toe; onderbreek lopend werk daarvoor niet. Stop pas wanneer de volledige wachtrij is afgehandeld.
- **Uitzondering:** bij een wijziging aan een enkel document zonder code werkt de supervisor zelf, zonder implementatieworker. Een reviewerpass is dan optioneel.
- **Communicatie:** houd antwoorden kort en duidelijk volgens Simplified Technical English (ASD-STE100). Noem de volgende actie. Gebruik nergens em-dash-tekens, ook niet in code, commentaar of commitberichten.

## Code best practices
- **Kleine, gerichte units:** één verantwoordelijkheid per klasse; pure logica gescheiden van I/O, zodat die goed te testen is.
- **Platformscheiding:** `backup-core` is pure Kotlin/JVM en bevat geen Android-code. Android-specifieke code hoort alleen in `app`. Zo blijft de kern herbruikbaar voor een desktopclient.
- **Afhankelijkheden via interfaces** (bijv. `RemoteFs`, `StateStore`), zodat implementaties in tests vervangen kunnen worden.
- **Veiligheid:** geen wachtwoorden of sleutels in code, logs of Git. Wachtwoorden op Android versleuteld via de Keystore. Host key van de NAS altijd controleren.
- **Geen cloud:** geen dependencies of diensten die gegevens naar derden sturen (analytics, crashrapportage, Firebase, ML Kit, online geocoding), behalve de cloud-backupdoelen van roadmap-fase 8 die de gebruiker zelf kiest (opt-in, standaard uit). Modellen en referentiedata worden met de app meegeleverd.
- **Gegevensintegriteit gaat voor snelheid:** nooit lokaal verwijderen zonder bewijs (grootte + SHA-256) dat de kopie op de NAS compleet is. De app verwijdert of overschrijft op de NAS niets automatisch; alleen expliciet door de gebruiker, of het veilig vervangen van een nieuwere versie uit een gekozen map. Enige uitzondering, goedgekeurd door de gebruiker: foto's en video's die de gebruiker in de app van de NAS heeft verwijderd en die de app daarbij zelf naar haar eigen prullenbakmap heeft verplaatst, verwijdert de app vanzelf permanent na het ingestelde aantal dagen, geteld vanaf dat verwijderen. Dat gebeurt per bestand, en alleen als de app er een eigen registratie van heeft en het bestand op de NAS daar vlak voor het verwijderen mee overeenkomt; anders blijft het staan. De app leegt nooit een hele map en raakt andere prullenbakken (zoals `.recycle` en `#recycle`) en bestanden van anderen nooit aan.
- **Duidelijke fouten:** fouten per bestand isoleren, zodat één mislukt bestand de rest van de backup niet stopt.
- Versies van dependencies staan centraal in `gradle/libs.versions.toml`.
- Alleen commentaar waar de code toelichting nodig heeft.

## Testen
- **Elke unit krijgt tests.** Een unit is pas af als de tests geschreven zijn en slagen.
- **Regressietests:** elke opgeloste bug krijgt een test die zonder de fix faalt. Gevoelig sync-gedrag (verbroken verbinding, hervatten, corrupte `.part`, naamconflicten, verkeerde host key) wordt expliciet afgedekt.
- **Na elke wijziging de volledige regressiesuite draaien** (`backup-core` én de Android-unit-tests), niet alleen de nieuwe tests of die van één module:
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

## Reviews
- **Onafhankelijke code-review** (door een aparte reviewer, mens of AI-review-agent, niet door wie de code schreef):
  - na elke afgeronde feature of roadmap-item, en in elk geval na hooguit ±10 commits;
  - altijd vóór het afvinken van een fase in de roadmap;
  - extra bij wijzigingen aan gegevensintegriteit (uploaden, verplaatsen, verwijderen, database-migraties) en concurrency.
- De review kijkt naar echte problemen: bugs, risico op gegevensverlies of overschrijven, race conditions, geheugen- en resource-lekken, I/O op de main thread, en gebroken platformscheiding. Geen stijl-opmerkingen.
- Elke bevinding wordt opgelost met een regressietest, of bewust afgewezen met een korte reden in de commit.
- Daarnaast tussendoor een korte zelfcontrole tegen deze afspraken (zijn de units klein, is er geen dubbele code, groeit een klasse niet te groot).

## Definition of done
1. Code geschreven volgens bovenstaande best practices.
2. Tests voor de unit (en regressietests waar van toepassing) toegevoegd.
3. `./gradlew test` slaagt volledig.
4. Wijziging gereviewd (zie [Reviews](#reviews)).
5. Aparte commit gemaakt en gepusht.
