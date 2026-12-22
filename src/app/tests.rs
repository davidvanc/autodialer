//! Hele belrondes, met een nagebootste telefoon.

use std::sync::atomic::{AtomicU32, Ordering};

use super::*;

struct Bench {
    app: App,
    waiting: Option<(u64, u64)>,
}

fn file() -> PathBuf {
    static COUNT: AtomicU32 = AtomicU32::new(0);
    let name = format!("autodialer-{}-{}.json", std::process::id(), COUNT.fetch_add(1, Ordering::SeqCst));
    let path = std::env::temp_dir().join(name);
    let _ = std::fs::remove_file(&path);
    path
}

impl Bench {
    fn new(numbers: &str) -> Self {
        let mut bench = Bench { app: App::open(file(), Local::now()), waiting: None };
        bench.send(Command::SetAccess { value: "080012345".into() });
        bench.send(Command::SetCode { value: "1234#".into() });
        bench.send(Command::AddNumbers { text: numbers.into() });
        bench
    }

    /// Voert een commando uit, onthoudt de wekker en geeft de rest van de acties terug.
    fn send(&mut self, command: Command) -> Vec<Action> {
        let reply = self.app.handle(command, Local::now());
        let mut rest = Vec::new();
        for action in reply.actions {
            match action {
                Action::Wait { seconds, token } => self.waiting = Some((seconds, token)),
                other => rest.push(other),
            }
        }
        rest
    }

    fn start(&mut self) -> Vec<Action> {
        self.send(Command::Start { scheduled: false, sees_answer: true, has_message: true })
    }

    /// Laat de lopende wekker aflopen.
    fn elapse(&mut self) -> Vec<Action> {
        let (_, token) = self.waiting.take().expect("geen wekker");
        self.send(Command::Elapsed { token })
    }

    fn ended(&mut self, cause: &str) -> Vec<Action> {
        self.send(Command::Ended { cause: cause.into() })
    }

    fn state(&mut self) -> State {
        self.app.handle(Command::State, Local::now()).state
    }

    fn results(&mut self) -> Vec<(String, String)> {
        self.state().log.into_iter().rev().map(|line| (line.number, line.result)).collect()
    }
}

fn call(number: &str) -> Vec<Action> {
    vec![Action::Call { number: number.into(), speaker: true }]
}

#[test]
fn hele_ronde_met_twee_nummers() {
    let mut bench = Bench::new("485111111\n485222222");
    assert_eq!(bench.start(), call("080012345,485111111,1234#"));
    for next in [call("080012345,485222222,1234#"), vec![]] {
        bench.send(Command::OffHook);
        assert_eq!(bench.waiting.unwrap().0, RING_SECONDS);
        assert_eq!(bench.send(Command::Answered), []);
        assert_eq!(bench.elapse(), [Action::Play]);
        assert_eq!(bench.send(Command::AudioDone), [Action::HangUp]);
        let after = bench.ended("local");
        if next.is_empty() {
            assert_eq!(after, [Action::Finish]);
        } else {
            assert_eq!(bench.state().numbers.len(), 1, "het eerste nummer is weg");
            assert_eq!(bench.elapse(), next);
        }
    }
    let state = bench.state();
    assert!(state.numbers.is_empty() && !state.running && state.problem.is_none());
    assert_eq!(state.log.len(), 2);
    // Een tweede start belt niemand meer.
    assert_eq!(bench.start(), [Action::Finish]);
}

#[test]
fn niet_opgenomen_is_ook_een_keer_gebeld() {
    let mut bench = Bench::new("485111111 \n 485222222 \n 485333333");
    bench.start();
    bench.send(Command::OffHook);
    assert_eq!(bench.elapse(), [Action::HangUp], "na te lang rinkelen");
    bench.ended("local");
    bench.elapse();
    bench.send(Command::OffHook);
    assert_eq!(bench.ended("busy"), []);
    bench.elapse();
    bench.send(Command::OffHook);
    bench.send(Command::Answered);
    bench.elapse();
    assert_eq!(bench.ended("remote"), [Action::Finish]);
    let results: Vec<_> = bench.results().into_iter().map(|(_, result)| result).collect();
    assert_eq!(results, ["Niet opgenomen", "In gesprek", "Opgehangen tijdens het bericht"]);
    assert!(bench.state().numbers.is_empty());
}

#[test]
fn zonder_zicht_op_opnemen_speelt_de_mp3_na_een_vaste_tijd() {
    let mut bench = Bench::new("485111111");
    bench.send(Command::Start { scheduled: true, sees_answer: false, has_message: true });
    bench.send(Command::OffHook);
    assert_eq!(bench.waiting.unwrap().0, BLIND_SECONDS + 11 + 30);
    assert_eq!(bench.elapse(), [Action::Play]);
}

#[test]
fn mp3_wacht_tot_nummer_en_code_ingetoetst_zijn() {
    let mut bench = Bench::new("485111111");
    bench.start();
    bench.send(Command::OffHook);
    assert_eq!(bench.state().status, "Belt 080012345 voor 485111111");
    assert_eq!(bench.send(Command::Answered), [], "nog geen mp3");
    // Twee pauzes van 3 s en 14 toetsen, en dan 30 seconden stil.
    assert_eq!(bench.waiting.unwrap().0, 11 + 30);
    assert_eq!(bench.elapse(), [Action::Play]);
}

#[test]
fn live_bellen_zonder_bericht() {
    let mut bench = Bench::new("485111111\n485222222");
    bench.send(Command::SetPlay { on: false });
    let live = |number: &str| vec![Action::Call { number: format!("080012345,{number},1234#"), speaker: false }];
    assert_eq!(bench.start(), live("485111111"));
    bench.send(Command::OffHook);
    let ringing = bench.waiting.unwrap().1;
    assert_eq!(bench.send(Command::Answered), []);
    assert_eq!(bench.state().status, "Live gesprek voor 485111111");
    // De app hangt nooit zelf op, hoelang het gesprek ook duurt.
    assert_eq!(bench.send(Command::Elapsed { token: ringing }), []);
    assert_eq!(bench.ended("local"), []);
    assert_eq!(bench.elapse(), live("485222222"), "zelf ophangen, dan het volgende");
    assert_eq!(bench.results(), [("485111111".into(), "Live gebeld".into())]);
}

#[test]
fn live_zonder_zicht_op_opnemen() {
    let mut bench = Bench::new("485111111");
    bench.send(Command::SetPlay { on: false });
    bench.send(Command::Start { scheduled: false, sees_answer: false, has_message: false });
    bench.waiting = None;
    bench.send(Command::OffHook);
    assert_eq!(bench.waiting, None, "geen wekker die ophangt");
    assert_eq!(bench.ended("remote"), [Action::Finish]);
}

#[test]
fn timer_belt_niet_live_en_niet_zonder_bericht() {
    let mut bench = Bench::new("485111111");
    let silent = Command::Start { scheduled: true, sees_answer: true, has_message: false };
    assert_eq!(bench.send(silent), [Action::Finish]);
    bench.send(Command::SetPlay { on: false });
    assert_eq!(bench.send(Command::Start { scheduled: true, sees_answer: true, has_message: true }), [Action::Finish]);
    let state = bench.state();
    assert!(state.problem.unwrap().contains("staat uit") && state.numbers.len() == 1);
}

#[test]
fn onthoudt_langs_welke_weg_het_bericht_ging() {
    for (direct, result) in [(true, PLAYED_DIRECT), (false, PLAYED_LOUD)] {
        let mut bench = Bench::new("485111111");
        bench.start();
        bench.send(Command::OffHook);
        bench.send(Command::Answered);
        bench.elapse();
        // Eerst rechtstreeks geprobeerd; de laatste melding telt.
        bench.send(Command::Playing { seconds: 50, direct: true });
        bench.send(Command::Playing { seconds: 50, direct });
        assert_eq!(bench.send(Command::AudioDone), [Action::HangUp]);
        bench.ended("local");
        assert_eq!(bench.results(), [("485111111".into(), result.into())]);
    }
}

#[test]
fn bericht_dat_blijft_hangen() {
    let mut bench = Bench::new("485111111");
    bench.start();
    bench.send(Command::OffHook);
    bench.send(Command::Answered);
    bench.elapse();
    bench.send(Command::Playing { seconds: 65, direct: true });
    assert_eq!(bench.waiting.unwrap().0, 65 + AUDIO_MARGIN_SECONDS);
    assert_eq!(bench.elapse(), [Action::HangUp]);
}

#[test]
fn wachttijd_voor_de_mp3() {
    let mut bench = Bench::new("485111111");
    bench.send(Command::SetCode { value: "".into() });
    bench.send(Command::SetWait { seconds: 45 });
    assert_eq!(bench.start(), call("080012345,485111111"));
    bench.send(Command::OffHook);
    bench.send(Command::Answered);
    assert_eq!(bench.waiting.unwrap().0, 7 + 45);
    assert!(bench.app.handle(Command::SetWait { seconds: 3000 }, Local::now()).error.is_some());
    assert_eq!(bench.state().wait, 45);
}

#[test]
fn bewaard_door_een_oudere_versie() {
    let path = file();
    std::fs::write(&path, r#"{"access":"080012345","numbers":[{"id":1,"number":"485111111"}]}"#).unwrap();
    let app = App::open(path, Local::now());
    assert_eq!((app.data.wait, app.data.numbers.len()), (30, 1));
}

#[test]
fn verkeerde_code_dan_hangt_de_andere_kant_op() {
    let mut bench = Bench::new("485111111");
    bench.start();
    bench.send(Command::OffHook);
    bench.send(Command::Answered);
    assert_eq!(bench.ended("remote"), [Action::Finish]);
    assert_eq!(bench.results()[0].1, "Opgehangen tijdens het intoetsen");
}

#[test]
fn zonder_nummer_bij_1_wordt_er_niet_gebeld() {
    let mut bench = Bench::new("485111111");
    for access in ["", "112"] {
        bench.send(Command::SetAccess { value: access.into() });
        assert_eq!(bench.start(), [Action::Finish]);
        let state = bench.state();
        assert!(state.problem.is_some() && state.numbers.len() == 1 && !state.running);
    }
}

#[test]
fn niet_kunnen_bellen_houdt_de_nummers() {
    let mut bench = Bench::new("485111111\n485222222");
    bench.start();
    assert_eq!(bench.send(Command::CallFailed { reason: "Geen toestemming".into() }), [Action::Finish]);
    let state = bench.state();
    assert_eq!((state.numbers.len(), state.problem.as_deref()), (2, Some("Geen toestemming")));

    bench.start();
    assert_eq!(bench.elapse(), [Action::Finish], "Android start de oproep nooit");
    assert_eq!(bench.state().numbers.len(), 2);
}

#[test]
fn stoppen() {
    let mut bench = Bench::new("485111111\n485222222");
    bench.start();
    bench.send(Command::OffHook);
    assert_eq!(bench.send(Command::Stop), [Action::HangUp]);
    assert_eq!(bench.ended("local"), [Action::Finish]);
    assert_eq!(bench.state().numbers.len(), 2, "nog niet opgenomen: blijft staan");

    bench.start();
    bench.send(Command::OffHook);
    bench.send(Command::Answered);
    bench.elapse();
    assert_eq!(bench.send(Command::Stop), [Action::HangUp]);
    assert_eq!(bench.ended("local"), [Action::Finish]);
    assert_eq!(bench.state().numbers.len(), 1, "wel gebeld: weg");
}

#[test]
fn ophangen_mislukt_dan_niet_verder_bellen() {
    let mut bench = Bench::new("485111111\n485222222");
    bench.start();
    bench.send(Command::OffHook);
    bench.send(Command::Answered);
    bench.elapse();
    bench.send(Command::AudioDone);
    assert_eq!(bench.elapse(), [Action::Finish]);
    let state = bench.state();
    assert_eq!(state.numbers.len(), 1);
    assert!(state.problem.unwrap().contains("Ophangen"));
}

#[test]
fn app_valt_uit_tijdens_het_bellen() {
    let mut bench = Bench::new("485111111\n485222222");
    bench.start();
    bench.send(Command::OffHook);
    let path = bench.app.path().to_path_buf();
    let mut again = Bench { app: App::open(path, Local::now()), waiting: None };
    let state = again.state();
    assert_eq!(state.numbers.len(), 1, "niet twee keer bellen");
    assert_eq!(state.numbers[0].number, "485222222");
    assert_eq!(state.log[0].number, "485111111");
}

#[test]
fn oude_wekkers_en_late_meldingen_doen_niets() {
    let mut bench = Bench::new("485111111");
    bench.start();
    let old = bench.waiting.unwrap().1;
    bench.send(Command::OffHook);
    assert_eq!(bench.send(Command::Elapsed { token: old }), []);
    assert_eq!(bench.send(Command::AudioDone), []);
    assert_eq!(bench.start(), [], "al bezig");
    assert!(bench.state().running);
}

#[test]
fn timer() {
    let mut bench = Bench::new("");
    assert_eq!(bench.state().next_run, None);
    bench.send(Command::SetTimer { on: true, hour: 14, minute: 0 });
    assert!(bench.state().next_run.unwrap() > Local::now().timestamp());
    // Lege lijst om 14u: stil niets doen.
    assert_eq!(bench.send(Command::Start { scheduled: true, sees_answer: true, has_message: true }), [Action::Finish]);
    assert_eq!(bench.state().problem, None);
    bench.send(Command::SetTimer { on: false, hour: 14, minute: 0 });
    assert_eq!(bench.state().next_run, None);
}

#[test]
fn dubbele_en_foute_nummers() {
    let mut bench = Bench::new("485111111");
    let reply = bench.app.handle(Command::AddNumbers { text: "485 11 11 11".into() }, Local::now());
    assert!(reply.error.is_some() && reply.state.numbers.len() == 1);
    let reply = bench.app.handle(Command::AddNumbers { text: "piet\n485222222".into() }, Local::now());
    assert!(reply.error.unwrap().contains("piet"));
    assert_eq!(reply.state.numbers.len(), 2);
}

#[test]
fn alles_blijft_bewaard_en_praat_json() {
    let mut bench = Bench::new("485111111");
    let path = bench.app.path().to_path_buf();
    let reply = bench.app.request(r#"{"op":"start","scheduled":false,"sees_answer":true,"has_message":true}"#, Local::now());
    assert!(reply.contains(r##"{"do":"call","number":"080012345,485111111,1234#","speaker":true}"##), "{reply}");
    let again = App::open(path, Local::now());
    assert_eq!((again.data.access.as_str(), again.data.code.as_str()), ("080012345", "1234#"));
    assert_eq!(again.data.numbers.len(), 1);
}
