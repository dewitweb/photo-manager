# Wijzigingslog

## [0.2.1] - Nog niet uitgebracht

### Oplossingen
- Nieuwe foto's en video's, zoals de eerste van een nieuw jaar, verschijnen nu op de NAS-tab: vanzelf na een back-up, en als je op Vernieuwen tikt. Eerder las Vernieuwen de nieuwste maanden niet opnieuw.

### Status
- De app controleert de NAS nu vanzelf kort nadat je foto's of video's hebt verwijderd, één keer voor verwijderingen kort na elkaar en hooguit ongeveer één keer per minuut als je doorgaat met verwijderen. Dit volgt "Alleen via wifi".
- Het resultaat van elke volledige NAS-controle staat nu op de Status-tab: ook van de controle na een back-up, na verwijderen en als je de NAS-tab opent. Eerder gaf alleen een tik op "NAS controleren" een resultaat. Bij het resultaat staat nu wanneer die controle klaar was.
- Het verwijderen van de laatste kopie van een bestand op de NAS wacht nu tot 30 seconden op het einde van een NAS-controle. Eerder mislukte dat meteen.

## [0.2.0] - 2027-01-02

### Uitsluitingen
- Sluit foto's en video's van de telefoon per app, per map of één voor één uit van de back-up, op een nieuw scherm Uitsluitingen in de instellingen.
- Als de NAS-kopie van een uitgesloten foto is verdwenen, meldt de app dat nu in een aparte groep, en je kunt de foto van daaruit openen. De foto wordt niet vanzelf opnieuw geback-upt.

### Galerij
- Zoom een foto op volledig scherm met twee vingers of dubbeltikken, en sleep om hem te verschuiven. Zolang hij is ingezoomd, zal vegen de foto niet verwijderen, vergrendelen of wisselen.
- Als een foto niet op volledig scherm kan worden geopend, zegt de app dat nu in plaats van een zwarte pagina te tonen.

### Status
- Als bestanden op je telefoon niet meer op de NAS staan, vraagt "Nu back-uppen" eerst of je die ook opnieuw wilt back-uppen, met de knoppen "Ook deze 3 back-uppen" en "Deze 3 overslaan" (het getal is het aantal ontbrekende bestanden).
- "Opnieuw back-uppen" zet geen bestanden meer in de wachtrij die geen back-up zou kopiëren, zoals video's terwijl Video's meenemen uit staat. De app zegt waarom.
- De app zegt nu "Ontbrekende bestanden" in plaats van "Verwijderd door een andere app", omdat de app niet weet wie een bestand heeft verwijderd.
- Bestanden die van de telefoon én de NAS verdwenen zijn, gaan uit de lijst nadat je op OK tikt. Als een bestand dat je eerder hebt bevestigd later van beide verdwenen is, waarschuwt de app opnieuw.
- De NAS-controle zegt hoeveel bestanden van de telefoon én de NAS zijn verdwenen, tot je op OK tikt. Die tellen niet mee als ontbrekende bestanden die opnieuw kunnen worden geback-upt, en ook niet als bestanden die nog op de NAS staan.

### Oplossingen
- Wachtende en mislukte bestanden van een extra map die je uit de instellingen hebt verwijderd, en video's terwijl Video's meenemen uit staat, blijven niet meer meetellen op de Status-tab.
- Een foto of video op volledig scherm blijft open als je de telefoon draait. Eerder ging de app terug naar de lijst.
- Nadat je de telefoon draait, sluit Terug eerst de foto op volledig scherm en daarna de open map.
- Bij de verschillen blijft Bewaren bij hetzelfde bestand. Eerder ging de tekst boven de foto over het volgende bestand en werkten de knoppen niet meer.
- Nadat je de telefoon draait, blijft de melding na het verwijderen staan, met Ongedaan maken zolang dat kan. Eerder was de melding weg, maar ging het verwijderen door.
- Een onderbroken terugzetactie kan verdergaan op Android 13 of ouder; eerder stopte die zonder melding.
- Miniaturen van NAS-video's zonder Synology-miniatuur kunnen laden op Android 11 en 12.
- Verbindingstest meldt een back-upmap met `.` of `..` in het pad in plaats van te sluiten.
- De updatecontrole accepteert ook de toekomstige bestandsnaam `photo-manager-<versie>-<versiecode>.apk`.

## [0.1.1] - 2026-12-30

### Testversie
- De testversie (debug) is een aparte app, Photo Manager TEST, met een eigen icoon, zodat die naast de officiële release kan worden geïnstalleerd.

### Instellingen
- Als je extra mappen kiest maar de map op de NAS leeg laat, markeert Instellingen nu dat veld en zegt wat je moet invullen.
- Back-upvoorwaarden en App-gegevens (database- en instellingen-back-up) hebben elk een eigen pagina in Instellingen; de schakelaar voor video's staat op de pagina Back-up.

### Back-up
- Als je de NAS of een NAS-map wijzigt tijdens een back-up, stopt die back-up en begint hij opnieuw voor het nieuwe doel. Een back-up naar de oude map loopt niet meer door.
- Na het instellen van een andere NAS-map tellen bestanden in de eerdere map niet meer als "Veilig op de NAS". De Status-tab toont ze op een aparte regel en de Telefoon-tab markeert ze.
- De volgende back-up kopieert de bestanden die nog op de telefoon staan en in je back-up zitten vanzelf naar de nieuwe NAS-map. De bestanden in de eerdere map blijven staan. Als een bestand niet kan worden gekopieerd, krijg je een melding en probeert de volgende back-up het opnieuw.
- De NAS-controle meldt nu hoeveel bestanden niet zijn gecontroleerd, omdat ze bij een andere NAS-map horen of omdat hun map er niet is. De app zegt dan niet meer dat alle bestanden op de NAS staan.
- De verschillen tussen telefoon en NAS kunnen weer worden vernieuwd als er bestanden in een eerdere NAS-map staan. Die bestanden worden als niet gecontroleerd getoond.
- Een bestand uit een extra map vervangt nu alleen zijn eigen oudere kopie op de NAS. Staat er een ander bestand op die plek, of is de kopie op de NAS gewijzigd, dan blijven beide bewaard, met een naam als "report (1).pdf". Eerder kon de NAS-kopie van een ander bestand verloren gaan. Een gewijzigd bestand dat bij het bijwerken nog op zijn back-up wachtte, kan eenmalig zo'n naam krijgen.
- De app sluit niet meer als de opslag van de telefoon vol is terwijl hij naar database-back-ups op de NAS zoekt. Hij zegt dat er niets naar de NAS wordt gekopieerd tot er ruimte is, en zoekt later opnieuw.

### Verwijderen
- "Alleen verwijderen als op de NAS" bewaart nu een foto waarvan de NAS-kopie niet in de NAS-map staat die nu is ingesteld. Als je van beide verwijdert, blijft die NAS-kopie bewaard.

### Vergrendelen
- Een vergrendelde foto blijft vergrendeld nadat je die terugzet, ook als de app tijdens het terugzetten stopt.
- Als een vergrendelde foto van de telefoon verdwijnt en dezelfde foto er nog staat of terugkomt, krijgt die foto de vergrendeling. Dit geldt ook bij een teruggezette database.

### Terugzetten
- Een schermafbeelding of WhatsApp-foto uit een eerdere NAS-map met een map per app gaat terug naar de eigen telefoonmap, niet naar de cameramap.
- Als er een back-up loopt, toont het terugzetten van een database nu dat het wacht. Je kunt het wachten annuleren.
- Als de NAS-instellingen zijn gewijzigd nadat de database-back-ups zijn opgezocht, wordt er niets teruggezet en vraagt de app je opnieuw te kiezen.
- Als het terugzetten van een database maar deels lukt, zegt de app nu wat wel en niet is gelukt. "Er is niets gewijzigd" verschijnt alleen als dat klopt.

## [0.1.0] - 2026-12-29

### Back-up
- Kopieert foto's, video's en gekozen mappen van de telefoon naar een Synology NAS via SFTP.
- Gaat bij een onderbroken upload verder waar die stopte.
- Controleert elk geüpload bestand op grootte en SHA-256-hash.
- Bewaart beide bestanden als twee verschillende foto's dezelfde naam hebben.
- Zet foto's en video's per jaar en maand, optioneel per bron-app.
- Werkt standaard alleen op wifi. Laden kun je er ook als voorwaarde bij zetten.
- Controleert of de back-ups nog op de NAS staan.
- Toont op de Status-tab waarom een gevraagde back-up wacht, zoals een lage batterij, ontbrekende wifi of ontbrekend opladen.
- Toont foto's en video's die alleen op de telefoon staan en nog niet zijn geback-upt als eigen groep in het overzicht van verschillen.

### Galerij
- Toont foto's en video's van de telefoon in een tijdlijn, met de back-upstatus per item.
- Vernieuwknop bovenaan de Telefoon-tab om nieuwe foto's en video's direct te tonen.
- Bladert door foto's en video's op de NAS per jaar en maand, en opent ze op volledig scherm.
- Toont bij elk NAS-bestand of het op de telefoon staat, ontbreekt of onbekend is.
- Deelt foto's en video's van de telefoon of de NAS met andere apps.
- Vergrendelt foto's en video's tegen verwijderen.

### Verwijderen
- Verwijderen vanuit de NAS-galerij vraagt altijd eerst om bevestiging en noemt het bestand. De vraag toont of er een prullenbakmap op de NAS is gevonden.
- Telefoonbestanden gaan naar de prullenbak van Android. Je kunt kiezen om ze alleen te verwijderen als de laatste back-up en NAS-controle tonen dat een back-up op de NAS veilig is (ook offline).
- Verwijderen van de telefoon wacht als je nog niet terug bent in de app wanneer de tijd voor Ongedaan maken voorbij is. Als je terugkomt, komen wachtende verwijderingen een voor een terug, elk met een eigen Ongedaan maken.
- Na een NAS-verwijdering zonder duidelijk antwoord telt de app dat NAS-bestand niet meer als back-up.

### Terugzetten
- Zet één bestand, een selectie of een hele map met submappen van de NAS terug naar de telefoon.
- Zet bestanden die al op de telefoon staan niet terug.
- Zet bestanden met een onbekende status pas terug na bevestiging.

### Instellingen en updates
- Vul het NAS-adres, de poort, de gebruikersnaam, het wachtwoord en de mappen in. Test de verbinding en bevestig de host key.
- Bewaart elke dag een kopie van de app-database op de NAS, in de map `photomanager backup`, na een geslaagde back-up.
- Als je verbinding maakt met een NAS die al kopieën heeft, kies je zelf of je er een terugzet.
- Bewaart de app-instellingen op de NAS, zonder het wachtwoord. Je kiest zelf of je ze terugzet.
- Een update wordt pas geïnstalleerd nadat je op Installeren tikt en dat in Android bevestigt.

### Privacy en beveiliging
- Het NAS-wachtwoord is versleuteld opgeslagen met de Android Keystore.
- De app onthoudt de host key van de NAS en stopt de back-up als die verandert.
- Geen clouddienst. Naast je NAS heeft de app alleen contact met GitHub: voor de dagelijkse updatecontrole (uit te zetten) en als je zelf zoekt, een update installeert of een hulplink opent.

### Bekende beperkingen
- Vereist Android 11 of nieuwer.
- Dit is geen volledige back-up. Bewaar belangrijke foto's en video's ook apart.
- Als een andere app een foto van de telefoon verwijdert voordat deze app die heeft geback-upt, bestaat er geen kopie op de NAS.
- Een verwijderd NAS-bestand kan definitief weg zijn. Dat hangt af van de prullenbak van je NAS.
- In gekozen mappen vervangt een gewijzigd bestand de oudere kopie op de NAS. Er is geen versiegeschiedenis.
- Buiten huis controleert de app nog niet of een VPN actief is.
