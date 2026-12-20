//! Telefoonnummers: opkuisen, controleren en samenstellen.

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

/// Kuist een voor- of achtervoegsel op. Een komma is daar een pauze van 3 seconden.
pub fn clean_affix(text: &str) -> Result<String, String> {
    let text = strip(text);
    match text.chars().find(|c| !c.is_ascii_digit() && !"+*#,".contains(*c)) {
        Some(c) => Err(format!("\"{c}\" kan niet. Gebruik cijfers, +, *, # of een komma (pauze).")),
        None => Ok(text),
    }
}

/// Haalt de nummers uit getypte of geplakte tekst: één per regel, of met komma's ertussen.
/// Geeft de goede nummers en de stukken die geen nummer zijn.
pub fn split(text: &str) -> (Vec<String>, Vec<String>) {
    let (mut good, mut bad) = (Vec::new(), Vec::new());
    for part in text.split(['\n', '\r', ',', ';', '\t']).map(str::trim).filter(|p| !p.is_empty()) {
        let number = strip(part);
        let valid = number.chars().any(|c| c.is_ascii_digit())
            && number.chars().all(|c| c.is_ascii_digit() || "+*#".contains(c));
        if valid {
            good.push(number);
        } else {
            bad.push(part.to_string());
        }
    }
    (good, bad)
}

/// Wat er echt gebeld wordt: voorvoegsel + nummer + achtervoegsel.
pub fn compose(prefix: &str, number: &str, suffix: &str) -> Result<String, String> {
    let dial = format!("{prefix}{number}{suffix}");
    let mut previous = None;
    for c in dial.chars() {
        // Een + staat vooraan, of na een code zoals #31#.
        if c == '+' && !matches!(previous, None | Some('#')) {
            return Err(format!("{dial}: de + staat midden in het nummer"));
        }
        previous = Some(c);
    }
    let main = dial.split(',').next().unwrap_or_default();
    let main = main.strip_prefix("#31#").or_else(|| main.strip_prefix("*31#")).unwrap_or(main);
    if EMERGENCY.contains(&main) {
        return Err(format!("{main} is een noodnummer en wordt niet automatisch gebeld"));
    }
    if main.chars().filter(char::is_ascii_digit).count() < 3 {
        return Err(format!("{dial} is te kort"));
    }
    Ok(dial)
}

/// Hoelang de tonen na de eerste komma duren, in hele seconden. Zolang wacht de mp3.
pub fn post_dial_seconds(dial: &str) -> u64 {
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
    fn voorvoegsel_nummer_achtervoegsel() {
        assert_eq!(compose("0032", "485123456", "99").unwrap(), "003248512345699");
        assert_eq!(compose("", "0485123456", "").unwrap(), "0485123456");
        assert_eq!(compose("#31#", "+32485123456", ",,1#").unwrap(), "#31#+32485123456,,1#");
    }

    #[test]
    fn plus_midden_in_het_nummer_mag_niet() {
        assert!(compose("0032", "+32485123456", "").is_err());
    }

    #[test]
    fn noodnummers_nooit() {
        for dial in [("", "112", ""), ("1", "12", ""), ("11", "2", ",,5"), ("#31#", "101", ""), ("", "1", "00")] {
            assert!(compose(dial.0, dial.1, dial.2).is_err(), "{dial:?}");
        }
        assert!(compose("", "0112112", "").is_ok());
    }

    #[test]
    fn opkuisen_en_splitsen() {
        let (good, bad) = split("0485 12 34 56\n+32 (0)3/123.45.67, 09-111 22 33;\n\nJan");
        assert_eq!(good, ["0485123456", "+3231234567", "091112233"]);
        assert_eq!(bad, ["Jan"]);
    }

    #[test]
    fn achtervoegsel_met_pauze() {
        assert_eq!(clean_affix(" ,, 12# ").unwrap(), ",,12#");
        assert!(clean_affix("ext 5").is_err());
    }

    #[test]
    fn tonen_duren_even() {
        assert_eq!(post_dial_seconds("0485123456"), 0);
        assert_eq!(post_dial_seconds("0485123456,,12#"), 8); // 6 s + 1,05 s
    }
}
