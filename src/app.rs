//! Het verloop, één keer per nummer: instelling 1 bellen, wachten op opnemen, nummer en
//! code intoetsen, het bericht spelen, ophangen, nummer wissen. Staat het bericht uit, dan
//! praat de gebruiker zelf (live) en hangt die ook zelf op.
//!
//! Kotlin stuurt een [`Command`] en krijgt een [`Reply`]: de toestand voor het scherm en
//! de [`Action`]s die nu uitgevoerd moeten worden.

use std::path::{Path, PathBuf};

use chrono::{DateTime, Local};
use serde::{Deserialize, Serialize};

use crate::store::{self, Data, Entry, LogLine, Timer};
use crate::{number, schedule};

/// Zolang mag het duren voor Android de oproep echt start.
const PLACE_SECONDS: u64 = 15;
/// Zolang rinkelt het voor we opgeven. Langer neemt meestal de voicemail op.
const RING_SECONDS: u64 = 45;
/// Ziet de app niet wanneer er opgenomen wordt, dan rekent ze op zoveel seconden. Het
/// intoetsen zelf wacht altijd op het opnemen: dat doet Android.
pub const BLIND_SECONDS: u64 = 20;
/// Langer dan dit wachten voor het bericht is een tikfout.
const MAX_WAIT_SECONDS: u64 = 300;
/// Zolang mag ophangen duren.
const HANG_UP_SECONDS: u64 = 10;
/// Rust tussen twee oproepen.
const PAUSE_SECONDS: u64 = 4;
const PLAYED_DIRECT: &str = "Bericht volledig afgespeeld";
const PLAYED_LOUD: &str = "Bericht afgespeeld langs de luidspreker";
/// Zolang mag het duren voor het bericht echt begint te spelen.
const LOAD_SECONDS: u64 = 15;
/// Vangnet als Android nooit meldt dat het bericht gedaan is.
const AUDIO_MARGIN_SECONDS: u64 = 10;

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum Command {
    /// Enkel de toestand opvragen.
    State,
    SetAccess { value: String },
    SetCode { value: String },
    SetPlay { on: bool },
    SetWait { seconds: u64 },
    SetTimer { on: bool, hour: u32, minute: u32 },
    AddNumbers { text: String },
    RemoveNumber { id: u64 },
    ClearLog,

    /// De startknop, of de timer (`scheduled`). `sees_answer`: ziet de app het opnemen?
    /// `has_message`: zit er een bericht in deze versie van de app?
    Start { scheduled: bool, sees_answer: bool, has_message: bool },
    Stop,
    /// De lijn is in gebruik: de oproep is vertrokken.
    OffHook,
    Answered,
    /// De lijn is weer vrij. `cause`: busy, rejected, error, of iets anders.
    Ended { cause: String },
    /// Android kon of mocht niet bellen.
    CallFailed { reason: String },
    /// Het bericht speelt, en duurt zo lang. `direct`: rechtstreeks in het gesprek, dus niet
    /// langs de luidspreker.
    Playing { seconds: u64, direct: bool },
    AudioDone,
    AudioFailed,
    /// Een `Wait` is om.
    Elapsed { token: u64 },
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "do", rename_all = "snake_case")]
pub enum Action {
    /// `speaker`: met de luidspreker aan, zodat de microfoon het bericht hoort.
    Call { number: String, speaker: bool },
    Play,
    HangUp,
    /// Stuur na zoveel seconden `Elapsed` met dit nummertje.
    Wait { seconds: u64, token: u64 },
    /// Klaar: de dienst mag stoppen.
    Finish,
}

#[derive(Debug, Serialize)]
pub struct Reply {
    pub state: State,
    pub actions: Vec<Action>,
    /// Waarom de vraag zelf niet kon, bijvoorbeeld een letter in de code.
    pub error: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct State {
    pub access: String,
    pub code: String,
    pub play: bool,
    pub wait: u64,
    pub timer: Timer,
    pub numbers: Vec<Row>,
    pub log: Vec<LogLine>,
    pub running: bool,
    pub status: String,
    /// Waarom het de vorige keer niet (verder) ging.
    pub problem: Option<String>,
    /// Seconden sinds 1970, of niets als de timer uit staat.
    pub next_run: Option<i64>,
}

#[derive(Debug, Serialize)]
pub struct Row {
    pub id: u64,
    pub number: String,
    pub calling: bool,
}

#[derive(Debug, Clone, PartialEq)]
enum Phase {
    Placing,
    Ringing,
    /// Opgenomen; Android toetst het nummer (en de code) in, en dan is het nog even wachten.
    Keying,
    Playing,
    /// De gebruiker praat zelf en hangt zelf op.
    Live,
    /// Het resultaat komt in "Gebeld" zodra de lijn vrij is.
    HangingUp { result: String, keep: bool },
    Pausing,
}

#[derive(Debug)]
struct Run {
    phase: Phase,
    entry: Option<Entry>,
    dial: String,
    sees_answer: bool,
    /// Het bericht spelen, of live bellen.
    play: bool,
    /// Het bericht gaat nu rechtstreeks het gesprek in.
    direct: bool,
    /// Na deze oproep niet meer verder.
    stopping: bool,
}

pub struct App {
    path: PathBuf,
    data: Data,
    run: Option<Run>,
    token: u64,
    problem: Option<String>,
}

impl App {
    pub fn open(path: PathBuf, now: DateTime<Local>) -> Self {
        let mut app = App { data: store::load(&path), path, run: None, token: 0, problem: None };
        // De app viel uit tijdens een oproep: dat nummer is gebeld en mag niet nog eens.
        let (dialed, waiting) = app.data.numbers.drain(..).partition(|entry| entry.dialed);
        app.data.numbers = waiting;
        for entry in Vec::<Entry>::from(dialed) {
            app.data.log(now.timestamp(), entry.number, "Gebeld, maar de app viel uit tijdens het gesprek");
        }
        app
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn request(&mut self, request: &str, now: DateTime<Local>) -> String {
        let reply = match serde_json::from_str(request) {
            Ok(command) => self.handle(command, now),
            Err(error) => self.reply(now, Vec::new(), Some(error.to_string())),
        };
        serde_json::to_string(&reply).expect("een antwoord is altijd JSON")
    }

    pub fn handle(&mut self, command: Command, now: DateTime<Local>) -> Reply {
        let before = self.data.clone();
        let mut actions = Vec::new();
        let mut error = self.apply(command, now, &mut actions).err();
        if self.data != before {
            if let Err(failure) = store::save(&self.path, &self.data) {
                error = Some(format!("Bewaren mislukt: {failure}"));
            }
        }
        self.reply(now, actions, error)
    }

    fn apply(&mut self, command: Command, now: DateTime<Local>, actions: &mut Vec<Action>) -> Result<(), String> {
        match command {
            Command::State => {}
            Command::SetAccess { value } => self.data.access = number::clean_access(&value)?,
            Command::SetCode { value } => self.data.code = number::clean_code(&value)?,
            Command::SetPlay { on } => self.data.play = on,
            Command::SetWait { seconds } => {
                if seconds > MAX_WAIT_SECONDS {
                    return Err(format!("Hoogstens {MAX_WAIT_SECONDS} seconden."));
                }
                self.data.wait = seconds;
            }
            Command::SetTimer { on, hour, minute } => {
                if hour > 23 || minute > 59 {
                    return Err("Dat uur bestaat niet.".into());
                }
                self.data.timer = Timer { on, hour, minute };
            }
            Command::AddNumbers { text } => self.add_numbers(&text)?,
            Command::RemoveNumber { id } => {
                if self.calling() == Some(id) {
                    return Err("Dit nummer wordt net gebeld.".into());
                }
                self.data.numbers.retain(|entry| entry.id != id);
            }
            Command::ClearLog => self.data.log.clear(),
            Command::Start { scheduled, sees_answer, has_message } => {
                self.start(scheduled, sees_answer, has_message, actions)
            }
            Command::Stop => self.stop(actions),
            Command::OffHook => self.off_hook(actions),
            Command::Answered => self.answered(actions),
            Command::Ended { cause } => self.ended(&cause, now, actions),
            Command::CallFailed { reason } => self.abort(reason, actions),
            Command::Playing { seconds, direct } if self.phase() == Some(&Phase::Playing) => {
                if let Some(run) = &mut self.run {
                    run.direct = direct;
                }
                self.enter(Phase::Playing, seconds + AUDIO_MARGIN_SECONDS, actions)
            }
            Command::Playing { .. } => {}
            Command::AudioDone if self.phase() == Some(&Phase::Playing) => {
                let direct = self.run.as_ref().is_some_and(|run| run.direct);
                self.hang_up(if direct { PLAYED_DIRECT } else { PLAYED_LOUD }, false, actions)
            }
            Command::AudioFailed if self.phase() == Some(&Phase::Playing) => {
                self.problem = Some("Het bericht kan niet afgespeeld worden.".into());
                self.set_stopping();
                self.hang_up("Opgenomen, maar het bericht speelde niet", false, actions);
            }
            Command::AudioDone | Command::AudioFailed => {}
            Command::Elapsed { token } if token == self.token => self.elapsed(now, actions),
            Command::Elapsed { .. } => {}
        }
        Ok(())
    }

    // --- De lijst -------------------------------------------------------------------

    fn add_numbers(&mut self, text: &str) -> Result<(), String> {
        let (good, bad) = number::split(text);
        let mut double = 0;
        for number in good {
            if self.data.numbers.iter().any(|entry| entry.number == number) {
                double += 1;
            } else {
                self.data.last_id += 1;
                self.data.numbers.push(Entry { id: self.data.last_id, number, dialed: false });
            }
        }
        match (bad.is_empty(), double) {
            (false, _) => Err(format!("Niet toegevoegd: {}", bad.join(", "))),
            (true, 0) => Ok(()),
            (true, _) => Err("Dat nummer staat al in de lijst.".into()),
        }
    }

    // --- Het bellen -----------------------------------------------------------------

    fn phase(&self) -> Option<&Phase> {
        self.run.as_ref().map(|run| &run.phase)
    }

    fn calling(&self) -> Option<u64> {
        self.run.as_ref()?.entry.as_ref().map(|entry| entry.id)
    }

    fn set_stopping(&mut self) {
        if let Some(run) = &mut self.run {
            run.stopping = true;
        }
    }

    /// Naar de volgende stap, met een wekker erbij. Oudere wekkers tellen dan niet meer.
    fn enter(&mut self, phase: Phase, seconds: u64, actions: &mut Vec<Action>) {
        self.token += 1;
        actions.push(Action::Wait { seconds, token: self.token });
        if let Some(run) = &mut self.run {
            run.phase = phase;
        }
    }

    fn start(&mut self, scheduled: bool, sees_answer: bool, has_message: bool, actions: &mut Vec<Action>) {
        if self.run.is_some() {
            return;
        }
        self.problem = None;
        if self.data.numbers.is_empty() {
            // De timer met een lege lijst is geen fout: er valt gewoon niets te doen.
            self.problem = (!scheduled).then(|| "Typ eerst een telefoonnummer.".into());
            return actions.push(Action::Finish);
        }
        let play = self.data.play;
        let problem = match (play, has_message) {
            (true, false) => Some("Er zit geen bericht in deze versie van de app."),
            // Niemand aan deze kant: dan hoort de klant alleen stilte.
            (false, _) if scheduled => Some("De timer belde niet: \"Bericht afspelen\" staat uit."),
            _ => None,
        };
        if let Some(problem) = problem {
            self.problem = Some(problem.into());
            return actions.push(Action::Finish);
        }
        self.run = Some(Run {
            phase: Phase::Pausing,
            entry: None,
            dial: String::new(),
            sees_answer,
            play,
            direct: false,
            stopping: false,
        });
        self.call_next(actions);
    }

    fn call_next(&mut self, actions: &mut Vec<Action>) {
        if let Err(error) = number::check_access(&self.data.access) {
            return self.abort(error, actions);
        }
        let Some(entry) = self.data.numbers.first().cloned() else {
            return self.finish(actions);
        };
        let dial = number::dial(&self.data.access, &entry.number, &self.data.code);
        if let Some(run) = &mut self.run {
            run.entry = Some(entry);
            run.dial = dial.clone();
        }
        let speaker = self.run.as_ref().is_some_and(|run| run.play);
        self.enter(Phase::Placing, PLACE_SECONDS, actions);
        actions.push(Action::Call { number: dial, speaker });
    }

    /// Zolang duurt het van opnemen tot het bericht mag beginnen.
    fn keying_seconds(&self) -> u64 {
        self.run.as_ref().map_or(0, |run| number::tone_seconds(&run.dial)) + self.data.wait
    }

    fn off_hook(&mut self, actions: &mut Vec<Action>) {
        if self.phase() != Some(&Phase::Placing) {
            return;
        }
        if let Some(id) = self.calling() {
            if let Some(entry) = self.data.numbers.iter_mut().find(|entry| entry.id == id) {
                entry.dialed = true;
            }
        }
        let Some(run) = &self.run else {
            return;
        };
        let (sees_answer, play) = (run.sees_answer, run.play);
        if !play && !sees_answer {
            return self.go_live();
        }
        let seconds = if sees_answer { RING_SECONDS } else { BLIND_SECONDS + self.keying_seconds() };
        self.enter(Phase::Ringing, seconds, actions);
    }

    fn answered(&mut self, actions: &mut Vec<Action>) {
        if self.phase() == Some(&Phase::Placing) {
            self.off_hook(actions);
        }
        if self.phase() != Some(&Phase::Ringing) {
            return;
        }
        if self.run.as_ref().is_some_and(|run| run.play) {
            self.enter(Phase::Keying, self.keying_seconds(), actions);
        } else {
            self.go_live();
        }
    }

    /// Vanaf hier beslist de gebruiker: geen wekker, en de app hangt niet op.
    fn go_live(&mut self) {
        self.token += 1;
        if let Some(run) = &mut self.run {
            run.phase = Phase::Live;
        }
    }

    fn play(&mut self, actions: &mut Vec<Action>) {
        self.enter(Phase::Playing, LOAD_SECONDS, actions);
        actions.push(Action::Play);
    }

    fn hang_up(&mut self, result: &str, keep: bool, actions: &mut Vec<Action>) {
        self.enter(Phase::HangingUp { result: result.into(), keep }, HANG_UP_SECONDS, actions);
        actions.push(Action::HangUp);
    }

    fn ended(&mut self, cause: &str, now: DateTime<Local>, actions: &mut Vec<Action>) {
        let (result, keep) = match self.phase() {
            Some(Phase::HangingUp { result, keep }) => (result.clone(), *keep),
            Some(Phase::Ringing) => {
                let result = match cause {
                    "busy" => "In gesprek",
                    "rejected" => "Oproep geweigerd",
                    "error" => "Oproep mislukt",
                    _ => "Niet opgenomen",
                };
                (result.into(), false)
            }
            Some(Phase::Keying) => ("Opgehangen tijdens het intoetsen".into(), false),
            Some(Phase::Playing) => ("Opgehangen tijdens het bericht".into(), false),
            Some(Phase::Live) => ("Live gebeld".into(), false),
            Some(Phase::Placing | Phase::Pausing) | None => return,
        };
        self.close_call(&result, keep, now);
        if self.run.as_ref().is_some_and(|run| run.stopping) || self.data.numbers.is_empty() {
            self.finish(actions);
        } else {
            self.enter(Phase::Pausing, PAUSE_SECONDS, actions);
        }
    }

    /// De oproep is voorbij: nummer weg uit de lijst en een regel in "Gebeld".
    fn close_call(&mut self, result: &str, keep: bool, now: DateTime<Local>) {
        let Some(entry) = self.run.as_mut().and_then(|run| run.entry.take()) else {
            return;
        };
        if keep {
            if let Some(kept) = self.data.numbers.iter_mut().find(|other| other.id == entry.id) {
                kept.dialed = false;
            }
        } else {
            self.data.numbers.retain(|other| other.id != entry.id);
        }
        self.data.log(now.timestamp(), entry.number, result);
    }

    fn elapsed(&mut self, now: DateTime<Local>, actions: &mut Vec<Action>) {
        let Some(run) = &self.run else {
            return;
        };
        match run.phase.clone() {
            Phase::Placing => self.abort("Android heeft de oproep niet gestart.".into(), actions),
            Phase::Ringing if run.sees_answer => self.hang_up("Niet opgenomen", false, actions),
            Phase::Ringing | Phase::Keying => self.play(actions),
            Phase::Playing => self.hang_up("Bericht afgespeeld", false, actions),
            Phase::HangingUp { result, keep } => {
                // Nooit verder bellen terwijl er misschien nog een lijn openstaat.
                self.close_call(&result, keep, now);
                self.problem = Some("Ophangen lukte niet. Kijk na of het gesprek nog loopt.".into());
                self.finish(actions);
            }
            Phase::Live => {}
            Phase::Pausing => self.call_next(actions),
        }
    }

    fn stop(&mut self, actions: &mut Vec<Action>) {
        self.set_stopping();
        match self.phase() {
            None | Some(Phase::HangingUp { .. }) => {}
            Some(Phase::Pausing) => self.finish(actions),
            // Nog niet opgenomen: het nummer blijft staan voor een volgende keer.
            Some(Phase::Placing | Phase::Ringing) => self.hang_up("Gestopt voor er opgenomen werd", true, actions),
            Some(Phase::Keying | Phase::Playing | Phase::Live) => self.hang_up("Gestopt tijdens het gesprek", false, actions),
        }
    }

    /// Er kon niet gebeld worden. De nummers blijven staan.
    fn abort(&mut self, reason: String, actions: &mut Vec<Action>) {
        if self.run.is_some() {
            self.problem = Some(reason);
            self.finish(actions);
        }
    }

    fn finish(&mut self, actions: &mut Vec<Action>) {
        self.run = None;
        self.token += 1;
        actions.push(Action::Finish);
    }

    // --- Het scherm -----------------------------------------------------------------

    fn status(&self) -> String {
        let waiting = self.data.numbers.len();
        let Some(run) = &self.run else {
            return match waiting {
                0 => "Geen nummers in de lijst".into(),
                1 => "1 nummer klaar".into(),
                n => format!("{n} nummers klaar"),
            };
        };
        let number = run.entry.as_ref().map_or("", |entry| entry.number.as_str());
        match run.phase {
            Phase::Placing | Phase::Ringing => format!("Belt {} voor {number}", self.data.access),
            Phase::Keying => format!("Opgenomen, toetst {number} in en wacht voor het bericht"),
            Phase::Playing => format!("Speelt het bericht voor {number}"),
            Phase::Live => format!("Live gesprek voor {number}"),
            Phase::HangingUp { .. } => "Hangt op".into(),
            Phase::Pausing => "Volgende nummer".into(),
        }
    }

    fn reply(&self, now: DateTime<Local>, actions: Vec<Action>, error: Option<String>) -> Reply {
        let Data { access, code, play, wait, timer, numbers, log, .. } = &self.data;
        let calling = self.calling();
        let rows = numbers.iter().map(|entry| Row {
            id: entry.id,
            number: entry.number.clone(),
            calling: calling == Some(entry.id),
        });
        let next = timer.on.then(|| schedule::next(timer.hour, timer.minute, &now)).flatten();
        Reply {
            state: State {
                access: access.clone(),
                code: code.clone(),
                play: *play,
                wait: *wait,
                timer: *timer,
                numbers: rows.collect(),
                log: log.clone(),
                running: self.run.is_some(),
                status: self.status(),
                problem: self.problem.clone(),
                next_run: next.map(|at| at.timestamp()),
            },
            actions,
            error,
        }
    }
}

#[cfg(test)]
mod tests;
