# Koppeling met Noodle Gallery

Dit document beschrijft een toekomstige koppeling tussen Photo Manager en
[Noodle Gallery](https://github.com/open-noodle/gallery). De koppeling is optioneel,
heeft geen invloed op de huidige directe SFTP-back-up en wordt achter bestaande
gebruikerskeuzes voorbereid. De storagelaag groeit via een backend-abstractie.

## Doel

Photo Manager kan in de loop der tijd naast een Synology NAS ook een Noodle Gallery-server
ondersteunen als back-updoel of leesbare galerij.

De gewenste eindtoestand is:

- een gebruiker kiest NAS, Gallery of beide als bestemming;
- Gallery-functies zoals gezichten, kaarten en gedeelde ruimtes blijven Gallery-serverfuncties;
- een bestaande NAS-back-up blijft onafhankelijk beschikbaar;
- upload, hervatten, controles en status blijven consistent;
- Gallery biedt servergalerij, AI-zoekfunctie, gezichten, kaarten en gedeelde ruimtes;
- Photo Manager behoudt zijn veilige back-up- en verwijderregels;
- serverproblemen blokkeren geen bestaande NAS-back-up.

Gallery moet op een geschikt apparaat of server draaien. Een eenvoudige NAS is geen vereiste host
voor dit project: de NAS kan als extern back-updoel dienen terwijl
Gallery elders draait.

## Architectuur

De opslag naar de telefoon blijft gescheiden van de bestandsbestemmingen:

```text
MediaStore en gekozen mappen
        |
        v
Backup-coördinator
        |
        +--> SFTP/NAS-backend
        |
        +--> Noodle Gallery/HTTP-backend
```

De kern krijgt een doel-abstractie met onder andere:

- verbinding testen;
- bestand uploaden;
- upload hervatten;
- grootte en SHA-256 controleren;
- bestand terughalen;
- een bronstatus ophalen.

Verwijderen valt niet in de eerste integratiefase. NAS-verwijdering blijft onder de
bestaande expliciete bevestiging en veiligheidscontrole. Gallery-verwijdering vraagt
later een apart ontwerp en mag niet automatisch een telefoonkopie verwijderen.

Deze abstractie sluit aan bij de algemene doelabstractie van [Fase 8](../ROADMAP.md#fase-8--alternatieve-back-updoelen-in-de-cloud-optioneel).
Gallery moet daarbij als één optionele back-end worden ontworpen, niet als een tweede
onafhankelijke opslaglaag naast de cloud-back-ends.

De Android-media-index, Room-database en WorkManager moeten niet rechtstreeks afhankelijk
worden van Gallery. Gallery-addons worden achter een aparte client geplaatst.

## Modellen en status

NAS- en Gallery-kopieën kunnen apart of tegelijk bestaan. De database moet daarom per
bestemming een eigen status bewaren.

Gebruik waar mogelijk server-asset-ID's van Gallery naast de lokale SHA-256. Een
servermediatype, thumbnail of synchronisatieversie is geen bevestiging dat de oorspronkelijke
upload correct is.

De Statusweergave moet duidelijk maken:

- alleen op de telefoon;
- alleen op de NAS;
- alleen op Gallery;
- op telefoon en NAS;
- op telefoon en Gallery;
- op NAS en Gallery;
- op telefoon, NAS en Gallery;
- per bestemming onbekend;
- per bestemming in behandeling, mislukt of uitgesloten;
- in behandeling of mislukt zolang een globale samenvatting nog nodig is.

## Fasen

### Fase 1 - API en ontwerp

- [ ] Het Noodle Gallery-protocol en de publieke API vastleggen.
- [ ] Authenticatie en sessievernieuwing onderzoeken.
- [ ] Compatibiliteit met Immich en oudere Gallery-versies bepalen.
- [ ] Upload-, deduplicatie-, status-, thumbnail- en downloadcontracten vastleggen.
- [ ] De opslagabstractie uit de huidige SFTP-kern losmaken.
- [ ] testservers en contracttests bouwen.

### Fase 2 - Alleen-lezen serverkoppeling

- [ ] Verbinding en serverversie controleren.
- [ ] Veilig inloggen en tokens versleuteld bewaren.
- [ ] Gallery-albums en tijdlijnen lezen.
- [ ] Thumbnails en volledige bestanden ophalen.
- [ ] Servermedia terugzetten naar de telefoon.
- [ ] Geen automatische verwijdering of upload inschakelen.

### Fase 3 - Gallery-back-up

- [ ] Upload naar Gallery implementeren.
- [ ] Hervatting en foutafhandeling toevoegen.
- [ ] Controle op serverasset, grootte en inhoud uitvoeren.
- [ ] Dedupe- en conflictgedrag afschermen.
- [ ] Een Gallery-back-upstatus per bestand tonen.
- [ ] Gallery als apart back-updoel in Instellingen aanbieden.

### Fase 4 - Meerdere bestemmingen

- [ ] NAS als standaard blijven behouden.
- [ ] Optioneel gelijktijdig NAS en Gallery gebruiken.
- [ ] Bestemmingsafhankelijke waarschuwingen en meldingen toevoegen.
- [ ] Lokale ruimte pas vrijgeven na aantoonbare verificatie op alle gekozen NAS-kopieën.
- [ ] Bij Gallery als enige bestemming niet automatisch lokale bestanden vrijgeven.
- [ ] Voor lokaal verwijderen een apart, expliciet Gallery-beleid ontwerpen.
- [ ] Verwijderingen per bestemming apart goedkeuren.

### Fase 5 - Migratie en publicatie

- [ ] Bestaande NAS-installaties migreren zonder dubbele bestanden.
- [ ] Een server switch, downgrade of vereiste versie duidelijk rapporteren.
- [ ] Volledige operationele handleiding toevoegen.
- [ ] Licentiegrenzen controleren.
- [ ] Alleen stabiele, geteste versie naar F-Droid publiceren.

## Veiligheidsregels

- Nooit een servergalerij als bewijs gebruiken voor een NAS-back-up.
- Geen automatische verwijdering op de NAS of telefoon op basis van Gallery-status.
- Gallery-dedupe nooit verwarren met een gecontroleerde NAS-kopie.
- Lokale ruimte alleen vrijgeven na grootte- en SHA-256-verificatie van de NAS-kopie;
  Gallery-status telt hiervoor niet als bewijs.
- Een bestand dat niet geverifieerd is, niet als veilig voor lokale verwijdering markeren.
- Serverasset-ID's opnieuw koppelen na herimport, serverwissel of bibliotheekherbouw.
- Een Gallery-server mag Photo Manager-accountgegevens niet buiten de API ontvangen.
- Een gefaalde serverupload stopt niet automatisch andere bestemmingen.
- Een onbevestigde NAS-verwijdering blijft in de bestaande wachtrij en veiligheidscontrole.

## Licentie en afhankelijkheden

Noodle Gallery is AGPL-3.0. Photo Manager is GPL-3.0-or-later. Een directe integratie kan
een wettelijke licentiecontrole vereisen, afhankelijk van distributie, gedeelde broncode en
bibliotheekgrenzen.

Voorkom dat serverbroncode, ondertekende sleutels of persoonlijke gegevens in deze
repository worden opgenomen. Werk met openbare API-contracten, testgegevens en fictieve
serverbestanden.
