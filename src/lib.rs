//! Autodialer: de kern, zonder Android.
//!
//! - `number`   maakt van voorvoegsel + nummer + achtervoegsel wat er gebeld wordt.
//! - `schedule` rekent uit wanneer de timer de volgende keer afgaat.
//! - `store`    bewaart alles als JSON.
//! - `app`      is het verloop: bellen, wachten op opnemen, mp3, ophangen, nummer wissen.
//! - `bridge`   is de brug met het Kotlin-deel.
//!
//! Kotlin meldt wat er gebeurt ("opgenomen", "mp3 klaar") en voert uit wat hier beslist
//! wordt ("bel", "speel", "hang op"). Zo is het hele verloop te testen zonder telefoon.

pub mod app;
mod bridge;
pub mod number;
pub mod schedule;
pub mod store;
