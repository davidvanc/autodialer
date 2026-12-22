//! Wat bewaard blijft: de nummers, de instellingen en wat er gebeld is.

use std::path::Path;
use std::{fs, io};

use serde::{Deserialize, Serialize};

/// Zoveel regels blijven er in "Gebeld" staan.
const LOG_LENGTH: usize = 200;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Data {
    /// Instelling 1: het nummer dat gebeld wordt.
    pub access: String,
    /// Instelling 2: de code die na het telefoonnummer ingetoetst wordt.
    pub code: String,
    /// Het ingesproken bericht afspelen. Uit: zelf live praten.
    pub play: bool,
    /// Zoveel seconden na de laatste toets begint het bericht.
    pub wait: u64,
    pub timer: Timer,
    pub numbers: Vec<Entry>,
    /// Het nieuwste eerst.
    pub log: Vec<LogLine>,
    pub last_id: u64,
}

impl Default for Data {
    fn default() -> Self {
        Data {
            access: String::new(),
            code: String::new(),
            play: true,
            wait: 30,
            timer: Timer::default(),
            numbers: Vec::new(),
            log: Vec::new(),
            last_id: 0,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct Timer {
    pub on: bool,
    pub hour: u32,
    pub minute: u32,
}

impl Default for Timer {
    fn default() -> Self {
        Timer { on: false, hour: 14, minute: 0 }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Entry {
    pub id: u64,
    pub number: String,
    /// De oproep is vertrokken. Valt de app nu uit, dan wordt er niet opnieuw gebeld.
    #[serde(default)]
    pub dialed: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LogLine {
    /// Seconden sinds 1970.
    pub at: i64,
    pub number: String,
    pub result: String,
}

impl Data {
    pub fn log(&mut self, at: i64, number: String, result: impl Into<String>) {
        self.log.insert(0, LogLine { at, number, result: result.into() });
        self.log.truncate(LOG_LENGTH);
    }
}

pub fn load(path: &Path) -> Data {
    let Ok(text) = fs::read_to_string(path) else {
        return Data::default();
    };
    serde_json::from_str(&text).unwrap_or_else(|_| {
        // Onleesbaar: opzij zetten in plaats van overschrijven.
        let _ = fs::rename(path, path.with_extension("kapot"));
        Data::default()
    })
}

/// Schrijft eerst naast het bestand, zodat een stroomstoring nooit een half bestand geeft.
pub fn save(path: &Path, data: &Data) -> io::Result<()> {
    let temporary = path.with_extension("nieuw");
    fs::write(&temporary, serde_json::to_vec_pretty(data)?)?;
    fs::rename(temporary, path)
}
