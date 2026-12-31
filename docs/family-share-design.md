# Ontwerp: foto's kopieren naar een gedeelde map

Status: ontwerp, gecontroleerd door een onafhankelijke reviewer op 2026-12-31. Deels gebouwd, nog niet getest op een telefoon: de wachtrij, het kopieren op de achtergrond en de instelling zijn er, net als de knop, het voorstelscherm en de status voor foto's op de telefoon. De NAS als bron is er nog niet. De NAS-kant staat in `docs/sftp-ontwerp.md` in de repo NAS001.

## Doel

De gebruiker kiest foto's of video's en tikt op **Kopieren naar gedeelde map**. De app zet een **kopie** in een gedeelde map op de NAS, in de map van de juiste dag of maand. Anderen zien die map via een netwerkmap of een galerij, zoals Noodle Gallery. Dat kan een gezin zijn, maar ook vrienden of een vereniging.

- De back-up in de eigen map blijft de enige back-up. Delen verandert daar niets aan.
- De app gebruikt geen API van de galerij. Het werkt met elke galerij die een map leest.
- Standaard uit. Zonder ingestelde gedeelde map is de knop er niet.
- De app is niet gebouwd voor een bepaald huishouden. De plaats van de gedeelde map en de indeling zijn instellingen. In de schermen staat nergens "gezin".

Niet in de eerste versie: stoppen met delen, automatisch delen, albums in de galerij en delen buiten het thuisnetwerk.

## Regels voor gegevensintegriteit

1. **Een gedeelde kopie is nooit bewijs van een back-up.** Hij komt niet in `content_index`, `backup_files` of `nas_managed_uploads` en telt niet mee voor "veilig op de NAS" of voor verwijderen op de telefoon.
2. **De back-up is nooit bewijs dat er is gedeeld.** De bestaande controle op gelijke inhoud zou anders de kopie in de eigen map vinden en het delen overslaan. Delen gebruikt daarom `dedupeByContent = false` en een eigen administratie.
3. **De app overschrijft, hernoemt en verwijdert niets in de gedeelde map**, behalve het eigen `.part`-bestand.
4. **Delen kan pas na een geslaagde back-up** van precies die inhoud (grootte en SHA-256).
5. De gedeelde map en de back-upmappen mogen elkaar niet bevatten en niet gelijk zijn. De instelling wordt anders geweigerd. Teruggezette instellingen gaan niet door het formulier. De controle staat daarom ook in `problems()`, in `isInNasRoot` en in `ShareRunner`. Bij overlap telt een pad onder de gedeelde map nooit als back-up. Een NAS kan een map onder twee namen tonen (`/home` en `/homes/x`), en dat ziet een vergelijking van paden niet. De handleiding waarschuwt daarvoor.
6. Verwijderen van een foto op de telefoon of in de back-up raakt de gedeelde kopie nooit.

## Map en naam

De gebruiker kiest de indeling in de instellingen:

| Indeling | Map | Gebruik |
|---|---|---|
| **Per dag** (standaard) | `jaar/jaarmaanddag omschrijving` | Mappen per gebeurtenis |
| **Per maand** | `jaar/maand`, zoals `2026/12` | Gelijk aan de indeling van de back-up |

Bij **per maand** is er geen omschrijving en geen keuze uit bestaande mappen: de map ligt vast. Alle andere regels gelden voor beide. De gekozen map staat per foto vast in de wachtrij, dus een andere indeling geldt alleen voor nieuwe kopieen. De rest van dit hoofdstuk beschrijft **per dag**:

```text
/photos/2026/20261231/IMG_1.jpg
/photos/2026/20261231 oudejaarsavond/IMG_1.jpg
```

- De dag komt uit de opnamedatum. Bij een foto is dat de lokale datum in EXIF, ook als daar een andere tijdzone bij staat: die dag toont een galerij ook. Een video heeft alleen een tijd in UTC, en de dag is dan die in de tijdzone van de telefoon. Zie ook **Onzekere datum**.
- Kiest de gebruiker zelf een dag, dan gaat die voor elke gevonden datum.
- De app zoekt in de jaarmap naar mappen die beginnen met de acht cijfers van die dag, gevolgd door het einde, een spatie of een streepje.

| Gevonden | Voorstel |
|---|---|
| Geen | Nieuwe map `jaarmaanddag`, met een optionele omschrijving |
| Een | Die map, bijvoorbeeld `20250426 koningsdag` |
| Meer | De gebruiker kiest |
| Een symbolische link | Melden. De app schrijft niet via een link en maakt niet vanzelf een tweede map. De gebruiker kan een andere map kiezen |

- Mappen van kopieen die nog wachten of zijn mislukt tellen mee. Het scherm toont dat zo'n map nog niet op de NAS hoeft te staan.
- Bij het akkoord kijkt de app nog een keer naar de mappen. Past het voorstel niet meer, of lukt het kijken niet, dan komt er niets in de wachtrij en ziet de gebruiker het nieuwe voorstel of het probleem.
- Foto's van meer dagen: standaard een map per dag. De gebruiker kan ook kiezen voor **een map voor alles**, met de eerste dag als datum. Elke foto houdt dan zijn eigen opnametijd als bestandstijd. Handig voor een vakantie.
- De omschrijving wordt alleen bij het delen gevraagd. De app hernoemt later geen mappen, want de galerij ziet de foto's dan als nieuw.
- De hele mapnaam, dus datum en omschrijving samen, gaat door `RemotePaths.sanitizeSegment`. `/`, `.` en `..` kunnen dus geen andere map aanwijzen en de naam blijft binnen 255 bytes. Een lege omschrijving wordt vooraf weggelaten, anders maakt die functie er `unnamed` van.
- Bestaat de naam al met andere inhoud, dan krijgt de kopie ` (1)`. Is de inhoud gelijk, dan is de foto al gedeeld en gebeurt er niets.

**Onzekere datum.** Een map kiezen op een verkeerde datum is erger dan vragen.

| Bron van de datum | Gebruik |
|---|---|
| Opnamedatum in het bestand zelf (EXIF of videogegevens) | Gebruiken |
| Datum in de bestandsnaam | Gebruiken, zichtbaar in het voorstel |
| Alleen `DATE_TAKEN` van de telefoon of de datum in de index | Tonen als suggestie, de gebruiker bevestigt |
| Alleen een maandmap (`2026/12`) of niets | De gebruiker kiest een dag |

De datum van de telefoon en de index is geen bewijs. Zonder opnamedatum bewaart de app daar de wijzigingstijd, en na terugzetten kan het de eerste dag van de maandmap zijn. Een WhatsApp-foto uit april kwam dan in een map van juni. De app leest de datum daarom bij het delen uit het bestand. Een galerij doet dat ook, dus map en galerij tonen dezelfde dag. De bestandstijd is het moment van de opname, met de tijdzone uit EXIF als die er is. Is alleen de dag bekend, dan is het 12:00 uur op die dag.

Het scherm toont altijd de mappen voordat er iets wordt gekopieerd.

## Bestandstijd

Foto's zonder opnamedatum in het bestand, zoals van WhatsApp, krijgen in de galerij de bestandstijd als datum. Zonder maatregel is dat het moment van delen.

`RemoteFs` krijgt daarom `setModifiedAt(path, instant)`. De app zet de opnamedatum op het `.part`-bestand, voor het hernoemen. Mislukt dat, dan gaat het delen door en meldt de app het bij de foto. De standaardversie in de interface meldt "niet ondersteund". `ProtectedRemoteFs` moet de nieuwe functie zelf afhandelen met `checkPath`, want `by delegate` slaat de controle anders over.

## Bron van de kopie

| Situatie | Bron |
|---|---|
| Origineel staat nog op de telefoon en de SHA-256 klopt | Telefoon |
| Alleen nog op de NAS | De back-up, gelezen via SFTP en weer weggeschreven |

- De bron moet dezelfde SHA-256 hebben als bij het akkoord. `UploadEngine` rekent nu alleen zelf een SHA-256 uit en vergelijkt die nergens mee. `TargetPlan` krijgt daarom `expectedSha256`. Klopt die niet, dan stopt deze foto voordat er een map of bestand wordt gemaakt.
- Lezen en schrijven tegelijk gebruikt twee SFTP-sessies. Het bestand gaat niet in zijn geheel naar het geheugen of de opslag van de telefoon.
- Kopieren op de server zelf (`copy-data`) kan later. De controle op SHA-256 blijft dan gelijk.

## Onderdelen

| Onderdeel | Module | Taak |
|---|---|---|
| `ShareFolderPlanner` | `backup-core` | Puur: datums en bestaande mappen naar een voorstel |
| `ShareTargetStrategy` | `backup-core` | Puur: gekozen map en bestand naar een `TargetPlan` met `KEEP_BOTH`, zonder zoeken op inhoud |
| `RemoteLocalFile` | `backup-core` | Een back-up op de NAS als bron |
| `RemoteFs.setModifiedAt` | `backup-core` | Bestandstijd zetten |
| `SharedCopyDao`, tabel `shared_copies` | `app` | Wachtrij en administratie |
| `ShareRunner`, `ShareWorker` | `app` | Uitvoeren op de achtergrond |
| Instelling, knop, voorstelscherm, status | `app` | Scherm |

`UploadEngine` wordt hergebruikt: `.part`, hervatten, controle van grootte en SHA-256, en hernoemen dat faalt als het doel bestaat. `TargetPlan` krijgt vier optionele velden. Zonder die velden werkt een back-up precies zoals nu.

| Veld | Reden |
|---|---|
| `modifiedAt` | Bestandstijd, zie hierboven |
| `expectedSha256` | Alleen de goedgekeurde inhoud delen |
| `partId` | Eigen naam voor het `.part`-bestand |
| `recoverReplace = false` | Nooit `.nas-backup-old-*` hernoemen. Dat kan van een lopende vervanging op een andere telefoon zijn |

**Eigen `.part`-naam.** De naam bestaat nu uit de map en de SHA-256. Twee telefoons die dezelfde foto delen, gebruiken dan hetzelfde bestand. De een kan het leegmaken nadat de ander het heeft gecontroleerd, en dan wordt een beschadigde kopie als goed gemeld. Elke regel in de wachtrij krijgt daarom een willekeurige `partId`, die na een herstart gelijk blijft zodat hervatten werkt.

`ProtectedRemoteFs` krijgt voor delen een eigen instantie die alleen schrijven onder de gedeelde map toestaat.

## Wachtrij

Tabel `shared_copies`: id (tekst, UUID), `partId`, host, gedeelde map, SHA-256, grootte, naam, opnamedatum, gekozen map, eindpad, status, foutmelding en een teller voor verbroken verbindingen. `host` is de vingerafdruk van de NAS samen met de gebruikersnaam, met de lengte van de vingerafdruk ervoor, zodat de tekst eenduidig is. Een andere gebruiker kan onder hetzelfde pad een andere map zien.

```text
PENDING -> DONE
        -> FAILED        (opnieuw proberen kan)
        -> SOURCE_GONE   (bron weg of gewijzigd, of vervangen door een later akkoord)
```

- Het akkoord van de gebruiker en de gekozen map staan vast in de tabel voordat er iets wordt geschreven.
- De worker draait op wifi en houdt `nasLock` per bestand vast, niet voor de hele lijst.
- Er loopt maar een `ShareRunner` tegelijk, achter een eigen mutex voor het hele proces. Die mutex omvat het lezen van de regel, het kopieren en het opslaan van het resultaat. Hij gaat pas open als het netwerkwerk echt is gestopt, ook na afbreken. Alleen de runner haalt een regel uit `PENDING`. Anders kan een oude poging een nieuwe afronden.
- De runner leest de regel opnieuw onder de mutex, vlak voor het kopieren.
- Is de foto op de telefoon verplaatst, dan zoekt de runner het origineel op SHA-256 voordat hij `SOURCE_GONE` meldt.
- Alleen het laatste akkoord voor een foto telt. Was hij mislukt en kiest de gebruiker een andere map, dan vervalt de oude regel (`SOURCE_GONE`), zodat opnieuw proberen hem niet terughaalt.
- Deelt de gebruiker een foto opnieuw die al wacht, dan verandert de regel niet en zegt de app dat hij al wacht.
- Meldt de runner `SOURCE_GONE`, dan verwijdert hij eerst het eigen `.part`-bestand van die regel. Lukt dat niet, dan blijft de uitkomst gelijk.
- `partId` is uniek in de tabel.
- Een lopende back-up houdt `nasLock` vast tot hij klaar is. Delen wacht dan, en het scherm toont dat. Een verwijderopdracht die tijdens het delen start, stopt met `BUSY` en probeert het later opnieuw. Dat is bestaand gedrag.
- Stopt de app na het hernoemen maar voor `DONE`, dan vindt de volgende poging gelijke inhoud op het doel en wordt het `DONE`.
- Delen twee telefoons tegelijk een bestand met dezelfde naam, dan faalt het tweede hernoemen. `UploadEngine` probeert dat niet opnieuw. `ShareRunner` doet dat wel, hooguit drie keer, en zoekt dan een nieuwe vrije naam.
- Een fout bij een foto stopt de andere niet.
- Verbreekt een foto in drie uitvoeringen op rij steeds de verbinding, zonder dat het `.part`-bestand groeit, dan wordt hij `FAILED`. Begint het `.part`-bestand opnieuw, dan telt de groei vanaf de nieuwe grootte. Bij de derde keer opnieuw beginnen wordt de foto ook `FAILED`, anders kan dat eindeloos doorgaan. Een NAS die niet bereikbaar is, telt niet mee. Opnieuw proberen begint weer bij nul.
- Een onverwachte fout bij het verbinden stopt de uitvoering. Alles blijft wachten tot een latere poging.
- Kan alleen de gebruiker het probleem oplossen, zoals een verkeerd wachtwoord, dan geldt een pauze van zes uur. Een NAS kan de telefoon anders blokkeren. In die pauze start de app niet vanzelf. Na de pauze start er ook niets op dat moment: de volgende start komt als de app op de voorgrond komt, na een back-up of na een wijziging van de instellingen. Een nieuw akkoord, opnieuw proberen, een back-up die op de NAS is ingelogd en een ander adres, gebruiker, wachtwoord of vingerafdruk beëindigen de pauze meteen.
- Wijzigt de regel voor wifi, dan krijgt een wachtende uitvoering de nieuwe regel. Een lopende kopie stopt daar niet voor.
- Na een uitvoering gaan wachtende verwijderopdrachten voor de NAS verder, behalve als de NAS de instellingen weigert.
- Is de gedeelde map, de NAS of de gebruiker intussen gewijzigd in de instellingen, dan gaat een wachtend bestand niet naar de nieuwe plek. Het wordt `FAILED` met uitleg.

De tabel is een nieuwe Room-versie, zonder wijziging van bestaande tabellen. De eigen back-up van de database controleert de tabellen streng. Die moet de nieuwe versie kennen en oude back-ups blijven lezen. Het id is een tekst: een automatisch nummer maakt de tabel `sqlite_sequence`, en die keurt de controle af. Dan mislukt elke back-up van de database. De inhoud van `shared_copies` gaat in de eerste versie niet mee: de app maakt de tabel leeg in de kopie en weigert een kopie waarin hij niet leeg is. Na terugzetten op een nieuwe telefoon weet de app dus niet meer wat al is gedeeld. Opnieuw delen naar dezelfde map geeft geen dubbele foto.

## Scherm

- Instellingen, **Waar op de NAS**: het veld **Gedeelde map (optioneel)** en, als dat is ingevuld, de indeling. Een ongeldige map of een overlap met een back-upmap staat bij het veld en blokkeert opslaan en testen. Beide waarden gaan mee in de back-up van de instellingen.
- **Verbinding testen** leest de gedeelde map alleen. De test meldt of de map ontbreekt, geen map is, via een koppeling wordt bereikt, niet leesbaar is of leeg is. Schrijven wordt daar niet getest.
- **Kopieren naar gedeelde map** in de selectiebalk en bij een geopende foto, op de telefoon en in het NAS-tabblad. Los van het Android-deelmenu.
- Voorstel: per dag of maand de map, het aantal foto's en of de map nieuw is.
- Foto's zonder back-up staan apart, met de keuze om ze eerst te back-uppen.
- Status bij de foto: wacht, gedeeld of mislukt. "Gedeeld" betekent: gekopieerd op dat moment. Een ander kan de kopie later verwijderen.

## Tests

- `IMG-20250426-WA0001.jpg` zonder opnamedatum en met een wijzigingstijd in juni komt in `20250426`. Een datum uit alleen de index vraagt om bevestiging.
- Planner: geen, een en meer mappen, `20250426koningsdag` telt niet mee, jaarwisseling, tijdzone, schrikkeldag, onbekende datum.
- Per maand: jaarwisseling, tijdzone, onbekende datum en een andere indeling terwijl er kopieen wachten.
- Omschrijving met `/`, `..`, leeg, spaties en emoji.
- Een gedeelde kopie maakt een foto niet "veilig op de NAS" en geeft geen verwijderen vrij.
- Een foto die al in de back-up staat, wordt toch gekopieerd.
- Verbroken verbinding, hervatten en een beschadigd `.part`.
- Stoppen op elk punt in de wachtrij geeft geen verlies en geen dubbele foto.
- Twee telefoons met dezelfde naam, met gelijke en met andere inhoud. Ook: B begint te schrijven tussen de controle en het hernoemen van A. `FakeNas` moet daarvoor een open bestand na hernoemen kunnen nadoen.
- Een `.nas-backup-old-*` van een andere telefoon blijft staan.
- Bron gewijzigd tussen kiezen en kopieren: er komt geen map en geen bestand.
- Bestandstijd gezet, geweigerd en niet ondersteund. Buiten de gedeelde map geweigerd door `ProtectedRemoteFs`.
- Gedeelde map binnen een back-upmap en andersom wordt geweigerd, ook na het terugzetten van instellingen.
- Een back-up van de database van de vorige versie blijft leesbaar. Een nieuwe back-up lukt ook met wachtende regels in `shared_copies`.
- De bestaande tests voor back-ups slagen zonder wijziging.

## Voor de release

Nog op te lossen of bewust te aanvaarden:

- Een schijf die niet is gekoppeld, kan een lege map op de koppelplaats achterlaten. De gedeelde map lijkt dan te bestaan, en de app schrijft op de verkeerde schijf. De verbindingstest waarschuwt bij een lege map, het kopieren zelf niet.
- Wijzigt de gedeelde map in de instellingen, dan blijft een `.part`-bestand in de oude map staan.
- Vervalt een mislukte kopie omdat de gebruiker een andere map kiest, dan kan het verborgen `.part`-bestand ervan op de NAS blijven staan.

## Bouwvolgorde

1. `backup-core`: planner, strategie, bestandstijd en de nieuwe velden in `TargetPlan`.
2. `app`: tabel, migratie en database-back-up.
3. `app`: wachtrij en worker, eerst alleen met de telefoon als bron.
4. `app`: instelling, knop en voorstelscherm. Eerst de indeling per maand toevoegen aan de planner en de strategie in `backup-core`.
5. De NAS als bron.

Elke stap heeft eigen tests, een onafhankelijke review en een aparte commit. Test op een echte telefoon gebeurt eerst met de testversie en een aparte testmap op de NAS.
