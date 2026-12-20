# Autodialer

Android-app die een vast nummer belt, na het opnemen een telefoonnummer en een code intoetst,
een mp3 afspeelt en ophangt. Dat doet ze één keer voor elk telefoonnummer in de lijst, op de
startknop of elke dag op een vast uur.

| Instelling | Wat |
|---|---|
| 1. Bel dit nummer | Het nummer dat altijd gebeld wordt. |
| 2. Code | Wordt na het telefoonnummer ingetoetst. |
| 3. Timer | Elke dag om bijvoorbeeld 14:00, of uitgeschakeld. |

## Wat er precies gebeurt

1. De app belt het nummer van instelling 1, via de gewone simkaart en met de luidspreker aan.
2. Er wordt opgenomen: 3 seconden later toetst ze het telefoonnummer in, en nog eens 3
   seconden later de code.
3. Daarna start de mp3.
4. De mp3 is gedaan: de app hangt op, haalt het telefoonnummer uit de lijst en noteert het
   resultaat in "Gebeld".
5. Na 4 seconden volgt het volgende telefoonnummer.

Een komma is 3 seconden wachten. Vraagt de andere kant om een hekje na het telefoonnummer, zet
dat dan vooraan in de code: `#1234#`. Moet er voor de mp3 langer gewacht worden: `1234#,,`.

- Elk nummer wordt één keer gebeld, ook als er niet opgenomen wordt (ophangen na 45 seconden)
  of als het in gesprek is. In "Gebeld" zet "Opnieuw" het terug in de lijst.
- Kon de gsm helemaal niet bellen, dan blijven de nummers staan.
- Stop voor het opnemen laat het nummer staan, Stop tijdens het gesprek niet.
- Noodnummers worden geweigerd, bij instelling 1 en in de lijst.

## Beperkingen

- **Geluid.** Android laat gewone apps geen geluid rechtstreeks in een simkaartgesprek
  steken. De mp3 klinkt dus door de luidspreker en de microfoon pikt hem op. De
  echo-onderdrukking van de gsm kan dat geluid verzwakken of wegfilteren; dat verschilt per
  toestel.
- **Zien wanneer er opgenomen wordt** vraagt het recht `MANAGE_ONGOING_CALLS`. De app kan dat
  niet zelf vragen; `bouw.ps1 -Installeer` geeft het via adb. Zonder dat recht start de mp3
  na een vaste tijd: 20 seconden plus het intoetsen. Het intoetsen zelf wacht altijd op het
  opnemen, want dat doet Android.
- **Nog niet op een echte gsm getest** (20-12-2026): het recht via adb, het intoetsen, en hoe
  goed de andere kant de mp3 hoort.
- Voor reclame met een belautomaat is in België vooraf toestemming van de ontvanger nodig
  (Wetboek van economisch recht, art. VI.110).

## Bouwen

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
