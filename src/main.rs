//! Ashigaru: unofficial Linux client for DJI RS gimbals. Not affiliated with DJI.

mod camera;
mod engine;
mod link;
mod motion;
mod protocol;
mod remote;
mod seek;
mod settings;
mod sony;
mod track;
mod ui;
mod wifi;

use anyhow::{Result, bail};
use engine::{Engine, Phase, Request};
use std::time::{Duration, Instant};

const HELP: &str = "\
Ashigaru - inoffizieller Linux-Client für DJI-RS-Gimbals

  ashigaru             Oberfläche starten
  ashigaru --simulate  Oberfläche mit Simulator starten
  ashigaru scan        Gimbals in Reichweite auflisten
  ashigaru cameras     Kameras für das Livebild auflisten (schaltet keine ein)
  ashigaru status [ADRESSE]
                       Lage und Aufnahmestatus anzeigen (bewegt nichts)
  ashigaru listen ADRESSE
                       10 s lang alle Meldungen ausgeben, zum Erforschen (bewegt nichts)
";

fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.iter().map(String::as_str).collect::<Vec<_>>()[..] {
        [] => ui::run(false),
        ["--simulate"] => ui::run(true),
        ["scan"] => scan().map(drop),
        ["cameras"] => {
            for c in camera::sources() {
                println!("{}  ({}){}", c.name(), c.about(), if c.wrong_mode() { "  falscher USB-Modus" } else { "" });
            }
            Ok(())
        }
        ["status"] => status(None),
        ["status", address] => status(Some(address)),
        ["listen", address] => listen(address),
        ["-h" | "--help"] => {
            print!("{HELP}");
            Ok(())
        }
        _ => bail!("Unbekannter Aufruf.\n\n{HELP}"),
    }
}

fn scan() -> Result<Vec<link::Found>> {
    println!("Suche ...");
    let found = tokio::runtime::Runtime::new()?.block_on(link::scan(Duration::from_secs(6)))?;
    for f in &found {
        println!("{}  {}  {} dBm", f.address, f.name, f.rssi);
    }
    if found.is_empty() {
        println!("Kein Gimbal gefunden. Ist er wach und die Ronin-App am Handy geschlossen?");
    }
    Ok(found)
}

/// Prints one line per kind of message. Only subscribes, sends no gimbal commands.
fn listen(address: &str) -> Result<()> {
    let found = scan()?;
    let Some(f) = found.into_iter().find(|f| f.address.to_string().eq_ignore_ascii_case(address)) else {
        bail!("Kein Gimbal mit dieser Adresse in Reichweite.");
    };
    let mut seen = std::collections::BTreeMap::new();
    tokio::runtime::Runtime::new()?.block_on(async {
        let mut link = link::Link::Ble(link::Ble::connect(f.address, f.address_type).await?);
        let mut frames = protocol::FrameBuffer::default();
        let end = tokio::time::Instant::now() + Duration::from_secs(10);
        while let Ok(data) = tokio::time::timeout_at(end, link.recv()).await {
            for f in frames.feed(&data?) {
                let e = seen.entry((f.src, f.cset, f.cid)).or_insert((0, Vec::new()));
                *e = (e.0 + 1, f.payload);
            }
        }
        anyhow::Ok(())
    })?;
    for ((src, cset, cid), (n, last)) in seen {
        println!("{src:02x}  {cset:02x}/{cid:02x}  {n:4}x  {last:02x?}");
    }
    Ok(())
}

fn status(address: Option<&str>) -> Result<()> {
    let mut found = scan()?;
    if let Some(address) = address {
        found.retain(|f| f.address.to_string().eq_ignore_ascii_case(address));
    }
    let [gimbal] = &found[..] else {
        bail!("Kein eindeutiger Gimbal. Gib bei mehreren die Adresse an: ashigaru status ADRESSE");
    };
    let engine = Engine::start(|| {});
    engine.send(Request::Connect(gimbal.clone()));
    let end = Instant::now() + Duration::from_secs(25);
    loop {
        std::thread::sleep(Duration::from_millis(50));
        let s = engine.snapshot();
        if let (Phase::Idle, Some((text, true))) = (&s.phase, &s.message) {
            bail!("{text}");
        }
        if let (Some((a, _)), Some(rec)) = (s.attitude, s.recording) {
            println!("Pan {:.1}°  Tilt {:.1}°  Roll {:.1}°", a.pan, a.tilt, a.roll);
            println!("Aufnahme: {}", if rec { "läuft" } else { "aus" });
            return Ok(());
        }
        if Instant::now() > end {
            bail!("Keine Statusdaten empfangen. Manche Modelle melden keine Lage.");
        }
    }
}
