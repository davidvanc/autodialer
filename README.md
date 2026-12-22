# Autodialer

Android-app die een vast nummer belt, na het opnemen een telefoonnummer en een code intoetst,
een ingesproken bericht afspeelt en ophangt. Dat doet ze één keer voor elk telefoonnummer in de
lijst, op de startknop of elke dag op een vast uur. Zet je het bericht uit, dan bel je live.

| Instelling | Wat |
|---|---|
| 1. Bel dit nummer | Het nummer dat altijd gebeld wordt. |
| 2. Code | Wordt na het telefoonnummer ingetoetst. Mag leeg blijven. |
| Bericht afspelen | Aan: het bericht speelt en de app hangt op. Uit: je praat zelf en hangt zelf op. |
| Wachten | Zoveel seconden na het intoetsen begint het bericht. Standaard 30. |
| 3. Timer | Elke dag om bijvoorbeeld 14:00, of uitgeschakeld. |

## Wat er precies gebeurt

1. De app belt het nummer van instelling 1, via de gewone simkaart.
2. Er wordt opgenomen: 3 seconden later toetst ze het telefoonnummer in, en als er een code
   is nog eens 3 seconden later die code.
3. Ze wacht 30 seconden (instelbaar) en speelt dan het bericht af,
   rechtstreeks in het gesprek (zie Beperkingen).
4. Het bericht is gedaan: de app hangt op, haalt het telefoonnummer uit de lijst en noteert het
   resultaat in "Gebeld".
5. Na 4 seconden volgt het volgende telefoonnummer.

Een komma is 3 seconden wachten. Vraagt de andere kant om een hekje na het telefoonnummer, zet
dat dan vooraan in de code: `#1234#`.

**Live bellen** (bericht uit): stap 1 en 2 zijn dezelfde, maar daarna doet de app niets meer. Hang
je zelf op, dan gaat het nummer uit de lijst en belt ze na 4 seconden het volgende. De timer
belt dan niet, want dan zou de klant alleen stilte horen.

- Elk nummer wordt één keer gebeld, ook als er niet opgenomen wordt (ophangen na 45 seconden)
  of als het in gesprek is. In "Gebeld" zet "Opnieuw" het terug in de lijst.
- Kon de gsm helemaal niet bellen, dan blijven de nummers staan.
- Stop voor het opnemen laat het nummer staan, Stop tijdens het gesprek niet.
- Noodnummers worden geweigerd, bij instelling 1 en in de lijst.

## Op een andere gsm zetten

Onderaan in de app staat **App delen**. Dat opent het deelscherm van Android, met Quick Share
erin, en geeft de app zelf door als `Autodialer.apk`. Het bericht zit erin, de nummers en de
instellingen niet. Op de andere gsm ontbreekt dan nog het recht om te zien wanneer er
opgenomen wordt, zie hieronder.

## Beperkingen

- **Geluid.** Android laat gewone apps geen geluid rechtstreeks in een simkaartgesprek steken.
  Een proces van adb mag dat wel. Daarom zit er een hulpje in de app (`Injector.kt`) dat je met
  `bouw.ps1 -Hulpje` start, na elke installatie en na elke herstart van de gsm. Zonder hulpje
  speelt het bericht door de luidspreker en moet de microfoon het opvangen. De gsm filtert dat
  weg als echo: een voicemail hoort dan niets. De app waarschuwt daarvoor.
- **Zien wanneer er opgenomen wordt** vraagt het recht `MANAGE_ONGOING_CALLS`. De app kan dat
  niet zelf vragen; `bouw.ps1 -Installeer` geeft het via adb. Zonder dat recht start het
  bericht na een vaste tijd: 20 seconden plus het intoetsen en het wachten. Het intoetsen zelf wacht altijd op het
  opnemen, want dat doet Android.
  Op een OPPO weigert adb dat recht zolang in de ontwikkelaarsopties **Machtigingscontrole
  uitschakelen** niet aan staat (gezien op een OPPO A6x 5G, Android 16).
- **Na een herstart van de gsm** zet je "Draadloze foutopsporing" aan en dubbelklik je op
  `Autodialer hulpje.cmd`. Dat start het hulpje op elke gekoppelde gsm waar het niet meer
  draait. Laat het bestand naast `hulpje.ps1` staan; voor op het bureaublad maak je er een
  snelkoppeling naar. adb moet in `platform-tools` in je gebruikersmap staan.
- **Bellen via wifi** moet uit staan. Zo'n gesprek loopt niet langs het gsm-gedeelte, en dan
  komt het bericht nergens aan. De app waarschuwt ervoor en neemt dan de luidspreker.
- **Getest** (22-12-2026) op een OPPO A6x 5G met Android 16 en een Galaxy Z Flip met Android 17:
  volledige rondes, met het bericht rechtstreeks in het gesprek.
- **Zonder hulpje lukt het niet.** De app kan via adb de rol `SYSTEM_CALL_STREAMING` krijgen, en
  daarmee `CALL_AUDIO_INTERCEPTION`. Op de Z Flip weigerde Android het geluid toch: het vraagt
  ook `MODIFY_PHONE_STATE`, en dat zit niet in die rol.
- In "Gebeld" staat langs welke weg het bericht ging. Wat het hulpje deed, staat op de gsm in
  `/data/local/tmp/autodialer_hulpje.log`.
- Voor reclame met een belautomaat is in België vooraf toestemming van de ontvanger nodig
  (Wetboek van economisch recht, art. VI.110).

## Bouwen

Zet eerst je eigen opname in `android/app/src/main/assets/bericht.wav` (16 bits, mono). Die staat bewust niet in
git: de repo is openbaar, een bericht aan klanten niet.

```powershell
.\bouw.ps1               # testen en de APK bouwen
.\bouw.ps1 -Installeer   # en op de verbonden gsm zetten
```

Getekend met de standaard testsleutel van Android op de pc. Zet de map niet te diep: Windows
breekt af bij paden boven de 260 tekens.

## Opbouw

- `src/`: de kern in Rust. `app.rs` beslist elke stap van een belronde en weet niets van
  Android, zodat alles zonder telefoon te testen is. Ook de nummers, de timer en het bewaren.
- `android/`: een dunne laag Kotlin die uitvoert wat Rust vraagt. `DialService` belt en
  speelt, `CallWatch` ziet het opnemen, `Timer` zet de wekker, `MainActivity` is het scherm.
- De tests in `android/app/src/test` laten het scherm, de dienst en het echte Rust-deel samen
  een ronde draaien met een nagebootste telefoon.
