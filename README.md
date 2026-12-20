# Autodialer

Android-app die een lijst telefoonnummers één keer belt, een mp3 afspeelt, ophangt en het
nummer uit de lijst haalt. Op de startknop, of elke dag op een vast uur.

| Instelling | Wat |
|---|---|
| 1. Voorvoegsel | Komt voor elk nummer, bijvoorbeeld `0032` of `#31#`. |
| 2. Achtervoegsel | Komt achter elk nummer. Een komma is 3 seconden pauze: `,,12#` toetst na het opnemen 12# in. |
| 3. Timer | Elke dag om bijvoorbeeld 14:00, of uitgeschakeld. |

Er wordt dus gebeld: voorvoegsel + nummer + achtervoegsel.

## Wat er precies gebeurt

1. De app belt het eerste nummer, via de gewone simkaart en met de luidspreker aan.
2. Er wordt opgenomen: na 1 seconde start de mp3.
3. De mp3 is gedaan: de app hangt op, haalt het nummer weg en noteert het resultaat in "Gebeld".
4. Na 4 seconden volgt het volgende nummer.

- Elk nummer wordt één keer gebeld, ook als er niet opgenomen wordt (ophangen na 45 seconden)
  of als het in gesprek is. In "Gebeld" zet "Opnieuw" het terug in de lijst.
- Kon de gsm helemaal niet bellen, dan blijven de nummers staan.
- Stop voor het opnemen laat het nummer staan, Stop tijdens het gesprek niet.
- Noodnummers worden geweigerd.

## Beperkingen

- **Geluid.** Android laat gewone apps geen geluid rechtstreeks in een simkaartgesprek
  steken. De mp3 klinkt dus door de luidspreker en de microfoon pikt hem op. De
  echo-onderdrukking van de gsm kan dat geluid verzwakken of wegfilteren; dat verschilt per
  toestel.
- **Zien wanneer er opgenomen wordt** vraagt het recht `MANAGE_ONGOING_CALLS`. De app kan dat
  niet zelf vragen; `bouw.ps1 -Installeer` geeft het via adb. Zonder dat recht start de mp3
  20 seconden na het bellen.
- **Nog niet op een echte gsm getest** (20-12-2026): het recht via adb, en hoe goed de andere
  kant de mp3 hoort.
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
