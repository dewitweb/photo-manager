# Ontwerp: prullenbak op de NAS

Status: ontwerp, gecontroleerd door een onafhankelijke reviewer op 2027-01-02, opmerkingen verwerkt, goedgekeurd door de gebruiker op 2027-01-02. Er is nog niets gebouwd.

## Doel

Verwijdert de gebruiker in de app een foto of video van de NAS, dan verplaatst de app het naar een verborgen prullenbakmap in de eigen back-upmap. Na een aantal dagen verwijdert de app het permanent.

- Instellingen: **Prullenbak op de NAS** (standaard aan) en **Dagen bewaren** (standaard 60).
- In de app: de prullenbak bekijken, een bestand terugzetten en een bestand permanent verwijderen.
- Komt na 0.2.0. Met de schakelaar uit verwijdert de app direct, zoals nu.

## Regels voor gegevensintegriteit

1. **Alleen wat in de administratie staat.** De app verwijdert uit de prullenbak alleen een bestand dat zij daar zelf heeft gezet, en alleen als het nog klopt met de administratie. Geen regel of geen overeenkomst: laten staan.
2. **Nooit een map leegmaken.** Ook **Prullenbak legen** (keuze 7) werkt de eigen regels af, een voor een. De app werkt per bestand en zoekt nooit in de prullenbak naar iets om te verwijderen. `.recycle`, `#recycle` en bestanden van anderen raakt zij niet aan.
3. **Mislukt verplaatsen is niet verwijderen.** Het bestand blijft staan en de app meldt het. Er is geen terugval naar direct verwijderen.
4. **Eerst vastleggen, dan doen.** Elke verplaatsing en verwijdering staat duurzaam in de database voordat de opdracht naar de NAS gaat.
5. **Een bestand in de prullenbak is nooit bewijs van een back-up.** Het pad komt niet in `backup_files`, `content_index`, `nas_managed_uploads` of `nas_index_files`. Anders slaat een back-up een foto over omdat er een kopie in de prullenbak staat.
6. **Nooit overschrijven**, ook niet bij terugzetten.

## Wat verwijdert de app nu op de NAS?

**Bestanden van de gebruiker, naar de prullenbak:**

| Plaats in de code | Wanneer |
|---|---|
| `DeleteExecutor.execute` via `NasDeleter.delete` | Alleen de NAS-kopie, direct, vanuit het NAS-tabblad |
| `DeleteExecutor.deleteSoleCopy` via `removeSoleCopy` | De laatste kopie van een bestand dat van de telefoon is verdwenen (`MissingGroupViewModel`) |
| `NasDeleteRunner` via `NasDeleter.deleteSoleCopy` | De wachtrij: samen met de telefoon, of vanuit de verschillen |

Dit zijn de enige drie plaatsen waar een opdracht van de gebruiker een bestand verwijdert. Ze lopen alle drie via `NasDeleteQueue.markSent` of `markDirectSent`, dus daar sluit de prullenbak op aan. **Alleen foto's en video's.** De app biedt voor andere bestanden uit een extra map nu nergens verwijderen van de NAS aan: het NAS-tabblad toont alleen foto's en video's, en de meldingen en de verschillen geven die keuze alleen voor bestanden uit de fotobibliotheek van de telefoon. Komt er toch een ander bestand langs, dan gaat het niet naar de prullenbak: het blijft staan en de app meldt het.

**Niet naar de prullenbak:**

| Plaats | Wat |
|---|---|
| `UploadEngine` | `.part`-bestanden |
| `UploadEngine.uploadReplacing` | De bewezen oudere versie van een gewijzigd bestand uit een extra map. Dit is vervangen, geen verwijderen door de gebruiker. Zie keuze 4 |
| `NasDeleter`, `Relocator` | Miniaturen in `@eaDir` en lege mappen. `Relocator` verplaatst foto's alleen |
| `ConnectionTester` | Het testbestand |

Oude databaseback-ups verwijdert de app op de NAS niet: `SnapshotStore` heeft daar geen code voor.

De miniaturen in `@eaDir` van een verplaatst bestand verwijdert de app, zoals nu. Blijven ze staan, dan toont de galerij bij een nieuw bestand met dezelfde naam de oude foto. Maakt Synology in de prullenbak zelf miniaturen (`<id>/@eaDir`), dan laat de app die staan, want zij heeft ze daar niet neergezet. **Bekende beperking:** na het opruimen kunnen dus een map en kleine afbeeldingen van de foto achterblijven. Of DSM dat in een verborgen map doet, is niet getest.

## Map en naam

```text
<back-upmap>/.photo-manager-trash/<id>/IMG_1.jpg
```

- `<id>` is een willekeurige UUID per bestand. Twee bestanden of twee telefoons kunnen elkaar dus niet raken, en de naam blijft gelijk.
- **Elke back-upmap heeft een eigen prullenbak**: een onder de map voor foto's en een onder de map voor extra mappen. Die kunnen op verschillende schijven staan, en hernoemen werkt alleen binnen een bestandssysteem. Ligt de ene back-upmap in de andere, dan telt de diepste. De app maakt een prullenbak pas als die nodig is. Bij een aparte map voor extra mappen is dat nu nooit, want daar biedt de app geen verwijderen aan.
- Ligt het bestand buiten beide mappen, of op een andere schijf die onder de back-upmap is gekoppeld, dan mislukt het verplaatsen en blijft het staan. De app kopieert niet: dat kost dubbel netwerk en geeft extra foutpunten.
- De app maakt de mappen een voor een, en alleen als de back-upmap zelf er is. `mkdirs` kan bij een niet gekoppelde schijf de hele back-upmap opnieuw maken, op de verkeerde schijf.
- De naam is gereserveerd: instellingen weigeren een back-upmap of extra map met deze naam in het pad.

**Wordt de map overal overgeslagen?** Ja, gecontroleerd in de code, ook in 0.1.0 en 0.1.1:

| Onderdeel | Waarom |
|---|---|
| Galerij (`NasBrowser`, `NasTreeWalker`, `NasMonthWalker`) | `isHidden` slaat elke naam met een punt vooraan over |
| Index (`NasIndexScan`) | Gebruikt dezelfde `isHidden`, en weigert ook een pad daarbinnen |
| NAS-controle (`NasVerifier`) en import (`NasPresence`) | Lezen alleen mappen van paden uit de administratie. Regel 5 houdt de prullenbak daarbuiten |
| Back-up (`UploadEngine`, `Relocator`) | Kijken alleen naar hun eigen doel. Een lege map met de prullenbak erin telt niet als leeg |

Een andere telefoon met 0.1.1 op dezelfde map ziet de prullenbak dus niet en ruimt hem niet op. Of Synology Photos en andere galerijen de map overslaan, is niet getest.

## Verplaatsen

**Wat doet hernoemen via SFTP?** Op 2027-01-02 getest op een echte OpenMediaVault-NAS (OpenSSH 10.0) en een Synology (OpenSSH 8.2): verplaatsen en terugzetten laten grootte, tijd en inhoud gelijk, en een bestaand doel wordt geweigerd met `FAILURE`, zonder wijziging. Een andere schijf is niet getest. De app gebruikt de gewone opdracht uit SFTP versie 3 (sshj zonder vlaggen), nooit `posix-rename`, want die overschrijft.

| Server | Verwacht gedrag |
|---|---|
| OpenSSH, zoals op OpenMediaVault | Gewoon bestand: eerst een harde link op de nieuwe naam, dan de oude naam weg. Bestaat het doel, dan faalt het. Kan het bestandssysteem geen links, dan eerst kijken en dan hernoemen, met een klein gat ertussen. Uit kennis van OpenSSH, niet nagekeken |
| Synology DSM | In de test hetzelfde. De oude naam kwam niet in `#recycle`, maar een verwijderd bestand ook niet. Het is dus niet bewezen voor een prullenbak die aan staat |
| MINA, in de tests | Faalt als het doel bestaat (broncode bekeken) |

Stopt een OpenSSH-server precies tussen de twee stappen, dan bestaan beide namen. De afhandeling hieronder houdt daar rekening mee.

**Volgorde:**

1. De bestaande controles, die per weg verschillen. De wachtrij en de laatste kopie controleren NAS, back-upmap, grootte en tijd; de wachtrij leest ook de hele inhoud. Het NAS-tabblad controleert bij een gewoon bestand alleen het slot en of iets anders het bestand nodig heeft. Een bestand dat er niet is, telt daar nu als verwijderd, ook als de schijf niet is gekoppeld.
   **Nieuw voor alle drie:** de back-upmap moet er zijn, anders gebeurt er niets en vergeet de app niets. Daarna legt de app grootte en tijd vast. Is de back-upmap er wel en het bestand niet, dan blijft het gedrag zoals nu.
2. `lstat` op elk deel van het pad onder de back-upmap: alleen echte mappen, en aan het einde een gewoon bestand. Bij een symbolische link stopt het en blijft het bestand staan. De back-upmap zelf mag wel een link zijn: die koos de gebruiker.
3. Map `.photo-manager-trash` en map `<id>` maken, en controleren dat het echte mappen zijn.
4. In een duurzame transactie: opdracht op `SENT` en een regel in de prullenbak op `MOVING`, met beide paden, grootte en tijd. Ook de back-upregels die dit bestand nu gebruiken, met hun SHA-256 (`nas_trash_refs`).
5. Hernoemen, een keer.
6. Op dezelfde verbinding `lstat` op beide paden: de oude weg, de nieuwe er met dezelfde grootte en tijd.
7. In een transactie: regel op `TRASHED`, opdracht op `DONE` en de NAS-kopie vergeten. `forgetNasCopy` werkt nu op pad; hier vergeet de app alleen de vastgelegde regels, en alleen als pad en SHA-256 nog gelijk zijn. De regel in `content_index` gaat alleen weg bij dezelfde SHA-256, het slot alleen als de oude plek leeg is. Een andere foto die intussen naar dit pad is geback-upt, houdt dus alles. Lukt alleen het vergeten niet, dan wordt de regel toch `TRASHED` en vraagt de opdracht om controle, zoals nu.

**Waarom eerst de regel?** Andersom, dus eerst hernoemen, geeft bij een crash een bestand in de prullenbak zonder regel. De app toont het dan niet, zet het niet terug en ruimt het nooit op. Met de regel eerst kan de app altijd nakijken wat er is gebeurd. Anders dan bij verwijderen is dat bij verplaatsen te zien.

**Na een fout, verbroken verbinding of herstart** kijkt de app op een verbinding die werkt, en alleen als de back-upmap er is:

| Oude plek | Prullenbak | Besluit |
|---|---|---|
| Weg | Klopt | Verplaatst: verder met stap 7 |
| Klopt | Weg | Niet verplaatst. Gaf de NAS antwoord, dan nu melden en de regel weg. Bleef het antwoord uit, dan pas na een uur, en met een verborgen regel (zie hieronder) |
| Zelfde inhoud | Klopt | Mogelijk is de NAS halverwege en verdwijnt de oude plek nog. Een uur wachten, dan opnieuw kijken. Staan beide er nog, dan is het niet verwijderd en meldt de app dat. Deze kopie in de prullenbak gaat nooit vanzelf weg (`auto_remove` uit) |
| Andere inhoud | Klopt | Verplaatst, en daarna zette iemand een nieuw bestand op de oude plek. Dat blijft staan |
| Weg | Weg | Onbekend: de gebruiker kijkt, zoals nu bij `SENT_UNKNOWN` |
| Niet te lezen | | Wachten en later opnieuw kijken |

Zelfde grootte en tijd telt als zelfde inhoud. Is alleen de tijd anders, dan leest de app beide bestanden.

De app stuurt de opdracht nooit vanzelf opnieuw. Tot het besluit blijft de opdracht open. Dat blokkeert, zoals nu, het verwijderen van de telefoonkopie die deze NAS-kopie nodig heeft. `recover()` zet zo'n opdracht nu na een herstart op "controleren"; voor een verplaatsing wordt dat eerst nakijken.

**Geen bewijs zolang het open is.** De back-upregels van dit pad gaan op "NAS-kopie onbekend" (`nasCopyUnknown`), zoals nu bij direct verwijderen. Nieuw is dat de NAS-controle en de back-up dit pad overslaan tot het besluit er is. Anders zetten zij het op veilig terwijl de NAS het nog kan weghalen. Dan blijft misschien alleen de kopie in de prullenbak over, en mag ook de telefoonkopie weg.

**Een slapende NAS** kan de opdracht ook na dat uur nog uitvoeren. Bij "niet verplaatst" na een uitgebleven antwoord verwijdert de app daarom eerst de lege map `<id>` met `rmdir`, zodat het hernoemen geen doel meer heeft. De regel blijft verborgen bestaan (`NOT_MOVED`) en de app kijkt er bij elke ronde naar. Staat het bestand later toch in de prullenbak, dan wordt de regel `TRASHED` zonder automatisch opruimen, geldt de back-up niet meer als bewezen, en meldt de app het met de keuze om terug te zetten.

**SHA-256 bij direct verwijderen.** Bij een beschermd origineel leest de app nu al de hele inhoud; die SHA-256 gaat mee in de regel. Bij een gewoon bestand uit het NAS-tabblad, en bij de laatste kopie, rekent de app geen SHA-256 uit. Een grote video eerst helemaal lezen laat de gebruiker lang wachten. De app verplaatst daarom direct met grootte en tijd, en rekent de SHA-256 daarna op de achtergrond uit. Zolang die ontbreekt, verwijdert de app het bestand nooit vanzelf. Terugzetten kan wel. Een SHA-256 uit een oude back-upregel neemt de app niet over: die bewijst niets over het bestand dat er nu staat.

## De administratie

Nieuwe tabel `nas_trash`, zonder wijziging aan bestaande gegevens:

| Veld | Gebruik |
|---|---|
| `id` | UUID, ook de mapnaam. Tekst, want een automatisch nummer maakt `sqlite_sequence` en die keurt `SnapshotValidator` af |
| `install_id` | Welke installatie het bestand verplaatste |
| `host` | Vingerafdruk van de NAS en gebruikersnaam. Niet het adres: een extra adres mag de prullenbak niet onbruikbaar maken |
| `root`, `original_path`, `name` | Back-upmap, oude pad en bestandsnaam. Het pad in de prullenbak staat niet in de tabel: de app bouwt het altijd zelf |
| `size`, `modified_at`, `sha256` | Om te vergelijken; `sha256` mag nog leeg zijn |
| `captured_at`, `was_original` | Voor de tijdlijn en de bescherming na terugzetten |
| `trashed_at`, `nas_trashed_at`, `due_at`, `nas_due_at` | Moment volgens de telefoon en de NAS, en wanneer de app zag dat de termijn voorbij was |
| `state`, `note`, `state_at`, `restore_path` | Voortgang en uitleg |
| `auto_remove` | Mag vanzelf weg; uit bij een regel uit een databaseback-up en bij een twijfelgeval van hierboven |

```text
MOVING -> TRASHED -> RESTORING -> (regel weg)
                  -> REMOVING  -> (regel weg)
       -> (regel weg), of NOT_MOVED (verborgen) -> TRASHED
```

**Het pad is nooit vrij te kiezen.** Het is altijd `<root>/.photo-manager-trash/<id>/<name>`. De app controleert dit bij het lezen van een databaseback-up en opnieuw voor elk verwijderen en terugzetten: `root` is precies een ingestelde back-upmap, `id` is een geldige UUID, `name` is een gewone bestandsnaam zonder `/` of `\` en niet `.` of `..`, en het oude pad ligt onder `root` en niet in een prullenbak. Een oude of gewijzigde databaseback-up kan zo nooit een gewone foto aanwijzen.

`nas_delete_intents` krijgt `to_trash`: wat de vraag aan de gebruiker beloofde. De app verwijdert alleen direct als de vraag dat zei **en** de schakelaar op dat moment uit staat. In alle andere gevallen gaat het bestand naar de prullenbak.

**Databaseversie.** Nu is het versie 5; `feature/family-share` gebruikt al 6. De prullenbak krijgt het eerste vrije nummer na samenvoegen. `SnapshotSchema` moet de nieuwe tabel, kolom en identiteit kennen en oude versies blijven lezen.

| Situatie | Gevolg |
|---|---|
| App opnieuw geinstalleerd, geen database teruggezet | Geen regels. De app laat de bestanden staan, voor altijd. Terughalen of opruimen kan op de NAS zelf |
| Database teruggezet | De databaseback-up bevat alleen regels op `TRASHED`, zonder `host` en `install_id`. Bij terugzetten neemt de app een regel alleen over als de controle van het pad hierboven slaagt en het bestand daar staat met dezelfde grootte en tijd. Bekijken en terugzetten kan. Vanzelf verwijderen staat uit (keuze 2) |
| Oudere databaseback-up | Nieuwere bestanden hebben geen regel en blijven staan. Regels van bestanden die al weg zijn, vallen af. Een regel die er al is, wint |
| Twee telefoons op een map | Elke telefoon ziet en beheert alleen wat zij zelf verplaatste. Hebben beide dezelfde regel na terugzetten, dan wint de eerste; de andere meldt "niet meer gevonden" |
| Andere NAS, gebruiker, vingerafdruk of back-upmap | De regels rusten: zichtbaar met uitleg, geen acties. Ze werken weer als de instelling terug is |

Een bestandje met gegevens naast elk bestand op de NAS lost de eerste rij op, maar is afgewezen: het is extra schrijfwerk dat ook half kan mislukken, en iedereen op de NAS kan het wijzigen.

## Permanent verwijderen

**Wat is "klopt"?** Alles tegelijk: het pad uit de regel, een gewoon bestand zonder links in het pad, dezelfde grootte, dezelfde wijzigingstijd en dezelfde SHA-256, opnieuw gelezen vlak voor het verwijderen. Dat geldt ook als de gebruiker zelf op **Permanent verwijderen** tikt. Ontbreekt de SHA-256 dan nog, dan rekent de app die eerst uit.

**Netwerk:** elk bestand wordt voor het verwijderen een keer helemaal gelezen. Duizend foto's van 4 MB zijn 4 GB; een video van 4 GB duurt bij 30 MB per seconde ruim twee minuten. Na direct verwijderen komt daar een keer lezen bij voor de eerste SHA-256. Daarom gebeurt dit vanzelf alleen op wifi, ook als **Alleen wifi** uit staat (keuze 1).

**Wanneer:** hooguit een keer per dag, na een back-up of NAS-controle, bij het openen van de app of via WorkManager. Android bepaalt het precieze moment. Het aantal dagen is dus een minimum. Oudste eerst, met dezelfde tijdslimieten en dezelfde aanpak op de voorgrond als `NasDeleteWorker`. Een fout bij een bestand stopt de andere niet.

**Klok.** Een verkeerde telefoonklok mag niets te vroeg verwijderen. Het verplaatsen verandert de tijd van de map `<id>`, en die tijd komt van de NAS. De app bewaart die tijd. Bij het opruimen maakt zij in de prullenbak een lege tijdelijke map, leest de tijd en verwijdert die map. Blijft die na een crash staan, dan is dat alleen een lege map. Een bestand is pas aan de beurt als het aantal dagen is verstreken volgens **beide** klokken. Gaat een klok terug of geeft de NAS geen tijd, dan wacht het.

**Eerst merken, een dag later verwijderen.** Liepen beide klokken achter op het moment van verwijderen, dan lijkt een bestand na het goedzetten ineens te oud. De app merkt een bestand daarom eerst als aan de beurt (`due_at` en `nas_due_at`) en toont dat in de prullenbak. Pas minstens 24 uur later, in een volgende ronde en volgens beide klokken, verwijdert zij het, als het dan nog steeds aan de beurt is. Dat geeft een dag om in te grijpen, maar maakt een verkeerde klok niet goed.

**Stappen:**

1. `OperationGate` en een eigen mutex voor de prullenbak; geen `nasLock` tijdens het lezen, anders wacht een back-up op een grote video.
2. Back-upmap en pad controleren (zie **Het pad is nooit vrij te kiezen**), grootte en tijd, en de hele inhoud lezen.
3. `nasLock` nemen, instellingen en regel opnieuw lezen, grootte en tijd opnieuw bekijken.
4. Regel duurzaam op `REMOVING`, dan een keer `removeFile`.
5. Bevestigd: eerst de regel weg, dan de map `<id>` met `rmdir`. Die opdracht faalt als er nog iets in staat, en dan blijft de map staan. De bestaande `RemoteFs.delete` is hier niet geschikt: die verwijdert ook een bestand.

Zonder antwoord kijkt de app later opnieuw. Is het bestand weg en is de map `<id>` er nog, dan is het klaar. Ontbreekt ook `<id>`, dan is dat geen bewijs: misschien is de schijf niet gekoppeld en zijn de mappen opnieuw gemaakt. De regel blijft dan staan met "niet gevonden", en alleen de gebruiker kan de melding sluiten. Staat het er nog, dan gaat de regel terug naar `TRASHED` en begint alles opnieuw met een volledige controle. Opnieuw sturen mag hier wel: het pad is uniek, dus een late eerste opdracht kan alleen hetzelfde bestand raken. Is het bestand intussen teruggezet, dan vindt die opdracht niets.

**Wat SFTP niet kan garanderen.** Er is geen opdracht "verwijder alleen als de inhoud klopt". Tussen de laatste blik en het verwijderen zit een kort gat. Zet iemand precies dan een ander bestand op precies dat pad, dan verdwijnt dat. Door de willekeurige mapnaam gebeurt dat niet per ongeluk. Ook een wijziging na de SHA-256 met dezelfde grootte en dezelfde tijd valt niet op. Wie op de NAS mag schrijven, kan de bestanden trouwens ook zelf verwijderen.

Klopt een bestand niet, dan blijft het staan en toont het scherm waarom. De app probeert het niet elke dag opnieuw te lezen.

## Terugzetten

1. Regel moet `TRASHED` zijn, het pad opnieuw gecontroleerd, het bestand een gewoon bestand met dezelfde grootte en tijd. De hele inhoud lezen is niet nodig: er gaat niets verloren.
2. Doel is het oude pad. Bestaat dat al, dan krijgt het bestand ` (1)` via `resolveConflict`, en de app noemt de nieuwe naam. De app vergelijkt de inhoud niet.
3. Ontbrekende mappen maakt de app een voor een, zonder links te volgen.
4. Regel duurzaam op `RESTORING` met `restore_path`, dan een keer hernoemen onder `nasLock`, dan beide paden bekijken. Daarna de regel weg en de lege map `<id>` met `rmdir`. Na een crash geldt dezelfde tabel als bij verplaatsen, omgekeerd. Staat het bestand op beide plekken, dan blijft de regel bestaan.

Maakt een andere telefoon precies tussen controle en hernoemen hetzelfde bestand, dan faalt het hernoemen op OpenSSH en zoekt de app een nieuwe naam. Op een bestandssysteem zonder harde links blijft een klein gat over.

**Database daarna:**

- Met een bekende SHA-256 komt het pad in `content_index`, met de opnamedatum, als die inhoud er nog niet in staat. De volgende back-up herkent het bestand dan en leest het eerst helemaal na, zoals altijd. Er komt geen tweede upload.
- Back-upregels komen niet terug. Ook "niet meer back-uppen" blijft staan zoals de gebruiker het koos. Een slot is er niet: een vergrendeld bestand komt nooit in de prullenbak.
- Was het bestand een beschermd origineel (`nas_originals`), dan krijgt ook een nieuwe naam die bescherming. Het oude pad houdt die al.
- Staat het bestand niet meer op de telefoon, dan is het daarna een gewoon NAS-bestand. Terugzetten naar de telefoon kan via het NAS-tabblad.

## Gevolgen voor wat er al is

- **In de app verwijderd, gedeelde inhoud, sloten:** de regels blijven gelijk. Na het verplaatsen vergeet de app de NAS-kopie zoals nu na verwijderen.
- **Ongedaan maken** (5 seconden) en annuleren in de wachtrij werken zoals nu, dus voor het verplaatsen. Daarna is er de prullenbak.
- **"Verwijderd van de NAS":** deze telefoon meldt niets, want de regels zijn vergeten. Een andere telefoon die hetzelfde NAS-bestand gebruikt, meldt het als verdwenen, zoals nu. Zij ziet deze prullenbak niet.
- **Laatste kopie:** de waarschuwing blijft. Alleen het deel over permanent verwijderen verandert.
- **Volle NAS:** verwijderen maakt pas ruimte vrij na het permanent verwijderen. Het scherm toont de totale grootte.
- **Schakelaar uit:** nieuwe verwijderingen zijn direct. Wat al in de prullenbak staat, blijft zichtbaar en houdt zijn termijn (keuze 3).
- **Ander aantal dagen:** geldt ook voor bestanden die er al staan. Zijn er door een lager aantal meteen bestanden aan de beurt, dan noemt de app het aantal en vraagt eerst een akkoord. Dat geldt ook bij het terugzetten van instellingen. Toegestaan: 1 tot en met 3650. Schakelaar en dagen zijn optionele velden in de instellingenback-up; oudere versies negeren ze.
- **Upgrade vanaf 0.2.0:** de schakelaar staat aan. Wachtende opdrachten krijgen `to_trash = 0`, maar gaan met de schakelaar aan toch naar de prullenbak. Opdrachten die al verstuurd waren, blijven gewone verwijderingen.
- **Terug naar een oudere versie:** Android staat dat alleen toe na verwijderen van de app, en daarmee zijn de regels weg. Oude versies lezen een nieuwere databaseback-up niet. De bestanden blijven op de NAS staan.

**Prullenbak van de NAS zelf.** Permanent verwijderen via SFTP kan op Synology in `#recycle` uitkomen; dat gebeurde in een test op 2026-12-28 voor de map `home`, maar niet in de test op 2027-01-02. Mogelijk komt ook bij verplaatsen een kopie in `#recycle`; dat is niet uitgesloten. Het bestand staat daar dan nog tot DSM die leegt, en neemt zo lang ruimte in. De app raakt `#recycle` niet aan en zegt dit in de vraag. Op de OpenMediaVault-NAS van de gebruiker heeft SFTP geen prullenbak: daar is permanent echt weg.

**Gedeelde map (`feature/family-share`).** De app verwijdert daar nu niets. Wat die functie nodig heeft: de gedeelde map mag de prullenbak niet bevatten of erin liggen, een bestand in de prullenbak is nooit een bron voor een kopie, en `ProtectedRemoteFs` en `ReadOnlyRemoteFs` moeten de nieuwe functies zelf afhandelen, want `by delegate` slaat de controle anders over. Komt er later "stoppen met delen", dan is daarvoor een eigen ontwerp nodig.

## Scherm

- **Instellingen, Prullenbak op de NAS:** schakelaar, aantal dagen en de knop **Prullenbak bekijken** met aantal en grootte. De knop staat ook in het menu van het NAS-tabblad.
- **Prullenbak:** lijst uit de administratie, nieuwste eerst, met miniatuur, oude map, verwijderdatum en resterende dagen, of "wordt binnenkort verwijderd". Tikken op een bestand opent de foto of video op volledig scherm (keuze 6), met dezelfde twee knoppen; openen verandert niets op de NAS. Een of meer bestanden selecteren, **Terugzetten** en **Permanent verwijderen**. De knop **Prullenbak legen** (keuze 7) verwijdert alle bestanden uit de lijst permanent.
- **Prullenbak legen:** de bevestiging noemt aantal en grootte. Alleen de regels op `TRASHED` die er op dat moment staan en die de bevestiging noemde, tellen mee; wat er daarna bij komt niet. Elk bestand volgt alle stappen van **Permanent verwijderen**, met de controle van de hele inhoud. Dat kan lang duren: de app toont de voortgang en heeft een knop **Stoppen**, die na het huidige bestand stopt. Een fout bij een bestand stopt de andere niet. Staat **Alleen wifi** aan en is er geen wifi, dan begint het niet. Het resultaat noemt hoeveel bestanden verwijderd zijn en hoeveel zijn blijven staan, met de reden. Stopt de app halverwege, dan gaat zij niet vanzelf verder.
- Regels die niet kloppen, rusten of wachten, staan apart met uitleg. Is het bestand weg, dan kan de gebruiker de melding sluiten.
- **Uitleg bij de schakelaar**, altijd zichtbaar (keuze 5): de teksten "Waar staat het bestand" en "Eigen prullenbak van de NAS" uit de tabel, in die volgorde. De app vult de echte back-upmap en het ingestelde aantal dagen in. Zijn er meer back-upmappen, dan heeft elke map een eigen prullenbakmap en noemt de app ze allemaal.
- Staat de schakelaar aan, dan zoekt de vraag bij verwijderen niet meer naar `#recycle`. Staat die uit, dan blijven de huidige teksten.

| Moment | Tekst |
|---|---|
| Vraag bij verwijderen | Het NAS-bestand gaat naar de prullenbak van de app. Na 60 dagen verwijdert de app het permanent. |
| Laatste kopie | Dit is mogelijk de laatste kopie. Je kunt het bestand 60 dagen terugzetten uit de prullenbak op de NAS. |
| Verplaatsen mislukt | Niet verwijderd. De app kon het bestand niet naar de prullenbak op de NAS verplaatsen. Het staat nog op dezelfde plek. |
| Later toch verplaatst | Dit bestand is later toch naar de prullenbak op de NAS verplaatst. De app verwijdert het niet vanzelf. Je kunt het terugzetten. |
| Resultaat onbekend | Het is niet bekend of het bestand is verplaatst. De app kijkt dit later na. |
| Permanent verwijderen | Permanent verwijderen? De app kan dit bestand daarna niet terugzetten. Heeft de NAS zelf een prullenbak, dan kan het daar nog staan. |
| Prullenbak legen | 34 bestanden (1,2 GB) permanent verwijderen? De app kan ze daarna niet terugzetten. Alleen bestanden die deze app in de prullenbak heeft gezet, worden verwijderd. Heeft de NAS zelf een prullenbak, dan kunnen ze daar nog staan. |
| Klopt niet | Dit bestand is op de NAS gewijzigd. De app verwijdert het niet. |
| Teruggezet met andere naam | Teruggezet als "IMG_1 (1).jpg", want de oude naam was al in gebruik. |
| Minder dagen | 12 bestanden staan er al langer dan 7 dagen. De app verwijdert ze dan permanent, op zijn vroegst over 24 uur. |
| Waar staat het bestand | Verwijder je een foto of video van de NAS, dan verplaatst de app die naar een eigen verborgen map op je NAS: `/home/fotos/.photo-manager-trash`. Dit is niet de prullenbak van de NAS zelf. Het bestand blijft daar 60 dagen staan en neemt zo lang ruimte in. Terugzetten doe je in deze app, bij Prullenbak bekijken. Na 60 dagen verwijdert de app het permanent. |
| Eigen prullenbak van de NAS | Heeft je NAS ook een eigen prullenbak, zoals Synology, en staat die aan? Dan kan daar nog een kopie komen. Die neemt extra ruimte in en blijft staan tot die prullenbak wordt geleegd, ook als deze app het bestand al permanent heeft verwijderd. Deze app leegt die prullenbak niet. |
| Schakelaar uit | Nieuwe verwijderingen zijn direct en mogelijk permanent. Bestanden die al in de prullenbak staan, houden hun termijn. |

## Tests

- **Fouten inbouwen:** stoppen of verbinding weg voor en na elke stap van verplaatsen, terugzetten en verwijderen, met en zonder dat de NAS de opdracht uitvoerde. Steeds: geen verlies, geen onbekend bestand, en de juiste uitkomst na een herstart. `FakeNas` krijgt daarvoor `lstat`, tijden, links en een fout voor of na een opdracht.
- Hernoemen mislukt (rechten, andere schijf, doel bestaat, volle schijf): het bestand blijft staan en er gaat nooit een `removeFile` uit. Beide namen bestaan, met gelijke en met andere inhoud. Een late opdracht na een verbroken verbinding, binnen een uur en daarna, ook tussen de link en het weghalen van de oude naam.
- Tijdens een open verplaatsing zet geen NAS-controle of back-up het pad op veilig, en de telefoonkopie blijft. Een andere foto die intussen op het oude pad staat, houdt slot, index en back-upregel.
- Back-upmap niet gekoppeld: geen mappen gemaakt, niets als verdwenen of klaar geteld, ook als de mappen op de verkeerde schijf opnieuw zijn gemaakt. Link als bestand, als map in het pad en als prullenbakmap.
- Prullenbak legen: dezelfde uitzonderingen als opruimen, een bestand dat er na de bevestiging bij kwam, stoppen halverwege, een fout bij een bestand, en een herstart.
- Opruimen laat staan: geen regel, andere grootte, tijd of inhoud, ontbrekende SHA-256, bestand van een ander in dezelfde map, `.recycle` en `#recycle`, een map `<id>/@eaDir`, en een ander bestand dan een foto of video.
- Klokken: telefoon vooruit, achteruit en goed; NAS vooruit, achteruit en zonder tijd; beide achter en daarna goed; precies op de grens; nooit merken en verwijderen in dezelfde ronde. Schakelaar om tussen akkoord en uitvoeren, in beide richtingen. Minder dagen vraagt akkoord.
- Terugzetten: naam bezet, map weg, naam bezet tussen controle en hernoemen, beschermd origineel. Daarna geen tweede upload, en de foto staat in de tijdlijn.
- Een foto die alleen in de prullenbak staat, wordt opnieuw geback-upt en telt niet als veilig. Galerij, index, NAS-controle en import zien niets van de prullenbak.
- Databasemigratie, oude databaseback-ups lezen, terugzetten van een oudere back-up, twee telefoons met dezelfde regel. Een gewijzigde databaseback-up met een ander `root`, een ongeldige `id`, of een naam met `/` of `..` wijst nooit een gewone foto aan.
- Echte SFTP-server (MINA) voor de nieuwe functies. Daarna met testbestanden op OpenMediaVault en Synology: bestaand doel, andere schijf, tijden en `#recycle`.

## Bouwstappen

Elke stap is een eigen commit met tests en een eigen review. De stappen 1 tot en met 5 en 7 raken gegevensintegriteit en krijgen een technische reviewer. Verplaatsen gaat pas aan als terugzetten werkt: anders staan er bestanden in een prullenbak die de gebruiker niet kan bereiken.

1. `backup-core`: `moveFile`, `makeDir` en `removeEmptyDir` in `RemoteFs`, `SftpRemoteFs` en `ProtectedRemoteFs`, elk een opdracht met onderscheid tussen geweigerd en onbekend, zoals `removeFile`. En een uitgebreide `FakeNas`. **Poort:** daarna de test op OpenMediaVault en Synology met testbestanden. Overschrijft hernoemen daar, of komt de oude naam in `#recycle`, dan eerst het ontwerp aanpassen. Stap 3 en verder beginnen pas als deze test slaagt.
2. `backup-core`: `NasTrash` (controles en handelingen per bestand) en `TrashExpiry` (puur: wat is aan de beurt volgens beide klokken).
3. `app`: `NasTrashDao`, tabellen `nas_trash` en `nas_trash_refs`, migratie, `to_trash`, databaseback-up en terugzetten daarvan.
4. `app`: verplaatsen vanuit de drie plaatsen, nakijken na een herstart. Nog uitgeschakeld.
5. `app`: terugzetten en zelf permanent verwijderen, zonder scherm.
6. `app`: instellingen, scherm Prullenbak en alle vraagteksten, in het Nederlands en Engels. Dan verplaatsen aanzetten.
7. `app`: `NasTrashRunner` en `NasTrashWorker`: SHA-256 aanvullen en vanzelf opruimen.
8. Documentatie: `features.md` en `how-to.md`, met waar de app het bestand bewaart en de uitleg over de eigen prullenbak van de NAS (keuze 5). In `how-to.md` stap voor stap: de prullenbak aan of uit zetten, het aantal dagen kiezen, bestanden bekijken, terugzetten, permanent verwijderen en de prullenbak legen. Verder beide changelogs, en de twee beloften dat de app nooit automatisch iets van de NAS verwijdert: `README.md` regel 3 en "haalt daar nooit automatisch iets weg" in `ROADMAP.md`.
9. Test op een telefoon met een testmap op de NAS, daarna de eindreview.

## Keuzes van de gebruiker

Vastgelegd op 2027-01-02:

1. **Controle voor permanent verwijderen:** de app leest het hele bestand, en doet dat vanzelf alleen op wifi.
2. **Na een herinstallatie met teruggezette gegevens:** bestanden die al in de prullenbak stonden, verwijdert de app pas vanzelf nadat de gebruiker dat een keer goedkeurt in het scherm Prullenbak.
3. **Prullenbak uitgezet:** bestanden die er al in staan, verwijdert de app na het aantal dagen, zoals bij het verwijderen was beloofd.
4. **Oude versies van gewijzigde bestanden uit een extra map:** gaan in de eerste versie niet naar de prullenbak.
5. **Eigen prullenbak van de NAS:** geen verdere test. Dat een verplaatst of permanent verwijderd bestand ook daar kan staan en extra ruimte inneemt, staat duidelijk in de documentatie en bij de instellingen. Daar staat ook in welke map de app het bestand tijdelijk bewaart, en dat dit niet de prullenbak van de NAS is. Daarmee is de poort van bouwstap 1 gehaald.
6. **Bestanden in de prullenbak bekijken:** vanuit de instellingen kan de gebruiker de bestanden in `.photo-manager-trash` bekijken, ook op volledig scherm, en verwijderen. Alleen bestanden uit de eigen administratie, zoals hierboven.
7. **Prullenbak legen:** er komt toch een knop om de hele prullenbak van de app te legen, met een bevestiging. Die verwijdert alleen bestanden uit de eigen administratie die kloppen.
