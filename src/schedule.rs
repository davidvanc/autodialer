//! Wanneer de dagelijkse timer afgaat.

use chrono::{DateTime, Days, TimeDelta, TimeZone};

/// De eerstvolgende keer dat het `hour`:`minute` is, strikt na `after`.
pub fn next<Tz: TimeZone>(hour: u32, minute: u32, after: &DateTime<Tz>) -> Option<DateTime<Tz>> {
    let today = after.date_naive();
    (0..3).find_map(|days| {
        let at = today.checked_add_days(Days::new(days))?.and_hms_opt(hour, minute, 0)?;
        let zone = after.timezone();
        // In het gat van de zomertijd bestaat 02:30 niet: dan een uur later.
        let at = zone
            .from_local_datetime(&at)
            .earliest()
            .or_else(|| zone.from_local_datetime(&(at + TimeDelta::hours(1))).earliest())?;
        (at > *after).then_some(at)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono_tz::Europe::Brussels;

    fn at(text: &str) -> DateTime<chrono_tz::Tz> {
        let naive = chrono::NaiveDateTime::parse_from_str(text, "%Y-%m-%d %H:%M:%S").unwrap();
        Brussels.from_local_datetime(&naive).earliest().unwrap()
    }

    #[test]
    fn vandaag_of_morgen() {
        assert_eq!(next(14, 0, &at("2026-12-20 10:00:00")), Some(at("2026-12-20 14:00:00")));
        assert_eq!(next(14, 0, &at("2026-12-20 14:00:00")), Some(at("2026-12-21 14:00:00")));
        assert_eq!(next(14, 0, &at("2026-12-31 18:00:00")), Some(at("2027-01-01 14:00:00")));
    }

    #[test]
    fn blijft_14_uur_na_de_uurwissel() {
        assert_eq!(next(14, 0, &at("2027-03-27 14:00:00")), Some(at("2027-03-28 14:00:00")));
        assert_eq!(next(14, 0, &at("2027-10-30 14:00:00")), Some(at("2027-10-31 14:00:00")));
    }

    #[test]
    fn uur_dat_niet_bestaat() {
        assert_eq!(next(2, 30, &at("2027-03-27 12:00:00")), Some(at("2027-03-28 03:30:00")));
    }
}
