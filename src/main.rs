mod desktop;
mod devices;
mod layout;
mod media;
mod player;

use std::{
    fs,
    path::PathBuf,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use anyhow::{Context, Result, ensure};
use clap::Parser;
use url::Url;

#[derive(Parser)]
#[command(version, about)]
struct Args {
    /// File with one RTSP or RTSPS URL per line, in grid order
    #[arg(long, conflicts_with = "demo")]
    sources: Option<PathBuf>,

    /// Open a four-tile synthetic grid
    #[arg(long, conflicts_with = "record_dir")]
    demo: bool,

    /// Open the desktop workspace and optionally preview a sources file
    #[arg(long, conflicts_with_all = ["demo", "record_dir", "headless", "duration"])]
    desktop: bool,

    /// Save each displayed camera's compressed video to segmented MP4
    #[arg(long)]
    record_dir: Option<PathBuf>,

    /// Target segment length in seconds, rounded to a keyframe
    #[arg(long, default_value_t = 60, value_parser = clap::value_parser!(u64).range(1..=3600))]
    segment_seconds: u64,

    /// Transmit the RTSP media over TCP with this jitter-buffer target
    #[arg(long, default_value_t = 200, value_parser = clap::value_parser!(u32).range(50..=3000))]
    latency_ms: u32,

    /// Frame rate of the composed grid
    #[arg(long, default_value_t = 15, value_parser = clap::value_parser!(i32).range(1..=60))]
    grid_fps: i32,

    /// Select hardware automatically or require a specific decode path
    #[arg(long, default_value = "auto", value_enum)]
    backend: media::BackendChoice,

    /// Decode and compose without creating a video window
    #[arg(long)]
    headless: bool,

    /// Stop and finalize files after this many seconds
    #[arg(long, value_parser = clap::value_parser!(u64).range(1..=86400))]
    duration: Option<u64>,
}

fn main() -> Result<()> {
    let args = Args::parse();
    let desktop = args.desktop || (args.sources.is_none() && !args.demo);
    let cameras = match args.sources {
        Some(path) => {
            let contents = fs::read_to_string(&path)
                .with_context(|| format!("Could not read sources file {}", path.display()))?;
            parse_sources(&contents)?
        }
        None => Vec::new(),
    };

    gstreamer::init().context("Could not initialize GStreamer")?;
    if desktop {
        ensure!(
            args.record_dir.is_none() && !args.headless && args.duration.is_none(),
            "Use --sources or --demo with recording, headless mode, or a timed run"
        );
        return desktop::run(cameras);
    }
    let recording = args
        .record_dir
        .map(|directory| create_recording_session(directory, args.segment_seconds))
        .transpose()?;
    let options = media::Options {
        cameras,
        recording,
        latency_ms: args.latency_ms,
        grid_fps: args.grid_fps,
        backend: args.backend,
        headless: args.headless,
        duration: args.duration.map(Duration::from_secs),
    };
    media::run(options)
}

fn parse_sources(contents: &str) -> Result<Vec<String>> {
    let mut cameras = Vec::new();
    for (index, line) in contents.trim_start_matches('\u{feff}').lines().enumerate() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let url = Url::parse(line).with_context(|| format!("Invalid URL on line {}", index + 1))?;
        ensure!(
            matches!(url.scheme(), "rtsp" | "rtsps")
                && url.host().is_some()
                && url.fragment().is_none(),
            "Expected an RTSP or RTSPS URL with a host on line {}",
            index + 1
        );
        cameras.push(url.into());
    }
    ensure!(
        !cameras.is_empty(),
        "The sources file contains no camera URLs"
    );
    ensure!(cameras.len() <= 32, "The grid accepts up to 32 camera URLs");
    Ok(cameras)
}

fn create_recording_session(directory: PathBuf, seconds: u64) -> Result<media::Recording> {
    let timestamp = SystemTime::now().duration_since(UNIX_EPOCH)?.as_millis();
    let session = directory.join(format!("session-{timestamp}-{}", std::process::id()));
    fs::create_dir_all(&directory)
        .with_context(|| format!("Could not create {}", directory.display()))?;
    fs::create_dir(&session)
        .with_context(|| format!("Could not create recording session {}", session.display()))?;
    println!("Recording to {}", session.display());
    Ok(media::Recording { session, seconds })
}
