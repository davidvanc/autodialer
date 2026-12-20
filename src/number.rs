//! Telefoonnummers: opkuisen, controleren en samenstellen tot één oproep.
//!
//! Er wordt altijd hetzelfde nummer gebeld (`access`, instelling 1). Pas na het opnemen
//! worden het telefoonnummer uit de lijst en de code (instelling 2) ingetoetst.

/// Hulpdiensten. Een automaat mag die nooit bellen.
const EMERGENCY: [&str; 4] = ["100", "101", "112", "911"];

/// Android wacht 3 seconden per komma, en een toon duurt met de stilte erna ± 0,35 s.
const PAUSE_MS: u64 = 3000;
const TONE_MS: u64 = 350;

/// Haalt weg wat mensen voor de leesbaarheid typen: spaties, punten, streepjes, haakjes.
fn strip(text: &str) -> String {
    let text = text.trim();
    // "+32 (0)485 …": de nul tussen haakjes hoort er internationaal niet bij.
    let text = if text.starts_with('+') || text.starts_with("00") {
        text.replacen("(0)", "", 1)
    } else {
        text.to_string()
    };
    text.chars().filter(|c| !c.is_whitespace() && !"./-()\u{2010}\u{2011}\u{2013}".contains(*c)).collect()
}

fn only(text: &str, extra: &str) -> Result<String, String> {
    let text = strip(text);
    match text.chars().find(|c| !c.is_ascii_digit() && !extra.contains(*c)) {
        Some(c) => Err(format!("\"{c}\" kan hier niet.")),
        None => Ok(text),
    }
}

/// Kuist instelling 1 op: het nummer dat gebeld wordt. Wat na een komma staat, wordt na
/// het opnemen ingetoetst.
pub fn clean_access(text: &str) -> Result<String, String> {
    only(text, "+*#,")
}

/// Kuist instelling 2 op: de code. Een komma is een pauze van 3 seconden.
pub fn clean_code(text: &str) -> Result<String, String> {
    only(text, "*#,")
}

/// Kan instelling 1 gebeld worden? Pas bij het starten nagekeken, niet tijdens het typen.
pub fn check_access(access: &str) -> Result<(), String> {
    let main = access.split(',').next().unwrap_or_default();
    if main.is_empty() {
        return Err("Vul eerst bij 1 het nummer in dat gebeld moet worden.".into());
    }
    let number = main.strip_prefix("#31#").or_else(|| main.strip_prefix("*31#")).unwrap_or(main);
    if number.trim_start_matches('+').contains('+') || number.find('+').is_some_and(|at| at > 0) {
        return Err(format!("Bij 1 staat een + midden in het nummer: {main}"));
    }
    if EMERGENCY.contains(&number) {
        return Err(format!("{number} is een noodnummer en wordt niet automatisch gebeld."));
    }
    if number.chars().filter(char::is_ascii_digit).count() < 3 {
        return Err(format!("Het nummer bij 1 is te kort: {main}"));
    }
    Ok(())
}

/// Haalt de nummers uit getypte of geplakte tekst: één per regel, of met komma's ertussen.
/// Geeft de goede nummers en de stukken die geen nummer zijn.
pub fn split(text: &str) -> (Vec<String>, Vec<String>) {
    let (mut good, mut bad) = (Vec::new(), Vec::new());
    for part in text.split(['\n', '\r', ',', ';', '\t']).map(str::trim).filter(|p| !p.is_empty()) {
        match only(part, "+*#") {
            Ok(number)
                if number.chars().filter(char::is_ascii_digit).count() >= 3
                    && !number[1..].contains('+')
                    && !EMERGENCY.contains(&number.as_str()) =>
            {
                good.push(number)
            }
            _ => bad.push(part.to_string()),
        }
    }
    (good, bad)
}

/// Wat Android moet bellen. Alles na de eerste komma toetst Android zelf in, en dat begint
/// pas als er opgenomen is.
pub fn dial(access: &str, number: &str, code: &str) -> String {
    // Een + is geen toets.
    let number = match number.strip_prefix('+') {
        Some(rest) => format!("00{rest}"),
        None => number.to_string(),
    };
    // Een hekje vooraan in de code sluit het nummer af: dat mag niet op zich laten wachten.
    let (close, code) = match code.strip_prefix('#') {
        Some(rest) => ("#", rest),
        None => ("", code),
    };
    let pause = if code.is_empty() || code.starts_with(',') { "" } else { "," };
    format!("{access},{number}{close}{pause}{code}")
}

/// Hoelang het intoetsen na het opnemen duurt, in hele seconden. Zolang wacht de mp3.
pub fn tone_seconds(dial: &str) -> u64 {
    let Some((_, after)) = dial.split_once(',') else {
        return 0;
    };
    let pauses = 1 + after.matches(',').count() as u64;
    let tones = after.chars().filter(|c| *c != ',').count() as u64;
    (pauses * PAUSE_MS + tones * TONE_MS).div_ceil(1000)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn eerst_bellen_dan_nummer_en_code_intoetsen() {
        assert_eq!(dial("080012345", "0485123456", "1234"), "080012345,0485123456,1234");
        assert_eq!(dial("080012345", "0485123456", ""), "080012345,0485123456");
        assert_eq!(dial("080012345,,1", "0485123456", ",,1234#,"), "080012345,,1,0485123456,,1234#,");
    }

    #[test]
    fn hekje_sluit_het_nummer_meteen_af() {
        assert_eq!(dial("080012345", "0485123456", "#1234#"), "080012345,0485123456#,1234#");
        assert_eq!(dial("080012345", "0485123456#", "1234#"), "080012345,0485123456#,1234#");
        assert_eq!(dial("080012345", "0485123456", "#"), "080012345,0485123456#");
    }

    #[test]
    fn plus_is_geen_toets() {
        assert_eq!(dial("+3280012345", "+32485123456", "1"), "+3280012345,0032485123456,1");
        assert!(clean_code("+1").is_err());
    }

    #[test]
    fn nummer_bij_1() {
        for good in ["080012345", "+3280012345", "#31#+3280012345", "080012345,,1", "1919"] {
            assert_eq!(check_access(good), Ok(()), "{good}");
        }
        for bad in ["", ",1", "12", "0032+32800", "112", "#31#101", "112,5"] {
            assert!(check_access(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn opkuisen_en_splitsen() {
        let (good, bad) = split("0485 12 34 56\n+32 (0)3/123.45.67, 09-111 22 33;\n\nJan\n112\n0485+3");
        assert_eq!(good, ["0485123456", "+3231234567", "091112233"]);
        assert_eq!(bad, ["Jan", "112", "0485+3"]);
        assert_eq!(clean_code(" 12 34# ").unwrap(), "1234#");
        assert!(clean_code("code 5").is_err());
    }

    #[test]
    fn intoetsen_duurt_even() {
        assert_eq!(tone_seconds("080012345"), 0);
        assert_eq!(tone_seconds("080012345,0485123456,1234"), 11); // 6 s + 14 x 0,35 s
    }
}
