use std::{
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use clap::ValueEnum;
use gstreamer::{self as gst, prelude::*};

pub struct Options {
    pub cameras: Vec<String>,
    pub recording: Option<Recording>,
    pub latency_ms: u32,
    pub grid_fps: i32,
    pub backend: BackendChoice,
    pub headless: bool,
    pub duration: Option<Duration>,
}

#[derive(Clone)]
pub struct Recording {
    pub session: PathBuf,
    pub seconds: u64,
}

#[derive(Clone, Copy, ValueEnum)]
pub enum BackendChoice {
    Auto,
    Software,
    D3d11,
    Vaapi,
}

#[derive(Clone, Copy, Debug)]
enum Backend {
    Software,
    D3d11,
    Vaapi,
}

impl Backend {
    fn select(choice: BackendChoice) -> Result<Self> {
        let native = if cfg!(windows) {
            Self::D3d11
        } else {
            Self::Vaapi
        };
        let selected = match choice {
            BackendChoice::Auto if native.available() => native,
            BackendChoice::Auto | BackendChoice::Software => Self::Software,
            BackendChoice::D3d11 => Self::D3d11,
            BackendChoice::Vaapi => Self::Vaapi,
        };
        ensure!(
            selected.available(),
            "{selected:?} is unavailable. Check the GPU driver and GStreamer plugins, or use --backend software."
        );
        Ok(selected)
    }

    fn available(self) -> bool {
        let supported = match self {
            Self::Software => return true,
            Self::D3d11 => cfg!(windows),
            Self::Vaapi => cfg!(target_os = "linux"),
        };
        supported
            && [
                self.compositor(),
                self.decoder(Codec::H264),
                self.decoder(Codec::H265),
            ]
            .iter()
            .all(|name| gst::ElementFactory::find(name).is_some())
    }

    fn compositor(self) -> &'static str {
        match self {
            Self::Software => "compositor",
            Self::D3d11 => "d3d11compositor",
            Self::Vaapi => "vacompositor",
        }
    }

    fn decoder(self, codec: Codec) -> &'static str {
        match (self, codec) {
            (Self::Software, Codec::H264) => "avdec_h264",
            (Self::Software, Codec::H265) => "avdec_h265",
            (Self::D3d11, Codec::H264) => "d3d11h264dec",
            (Self::D3d11, Codec::H265) => "d3d11h265dec",
            (Self::Vaapi, Codec::H264) => "vah264dec",
            (Self::Vaapi, Codec::H265) => "vah265dec",
        }
    }

    fn sink(headless: bool) -> &'static str {
        if headless {
            return "fakesink";
        }
        #[cfg(target_os = "linux")]
        {
            if std::env::var_os("WAYLAND_DISPLAY").is_some()
                && gst::ElementFactory::find("waylandsink").is_some()
            {
                return "waylandsink";
            }
            if std::env::var_os("DISPLAY").is_some()
                && gst::ElementFactory::find("ximagesink").is_some()
            {
                return "ximagesink";
            }
        }
        if cfg!(windows) && gst::ElementFactory::find("d3d11videosink").is_some() {
            return "d3d11videosink";
        }
        "autovideosink"
    }
}

#[derive(Clone, Copy)]
pub(crate) enum Codec {
    H264,
    H265,
}

impl Codec {
    pub(crate) fn from_rtp(caps: &gst::CapsRef) -> Option<Self> {
        let media = caps.structure(0)?;
        if media.get::<&str>("media").ok()? != "video" {
            return None;
        }
        match media.get::<&str>("encoding-name").ok()? {
            "H264" => Some(Self::H264),
            "H265" => Some(Self::H265),
            _ => None,
        }
    }

    pub(crate) fn elements(self) -> (&'static str, &'static str, &'static str) {
        match self {
            Self::H264 => ("rtph264depay", "h264parse", "avc"),
            Self::H265 => ("rtph265depay", "h265parse", "hvc1"),
        }
    }
}

pub fn run(options: Options) -> Result<()> {
    let backend = Backend::select(options.backend)?;
    let demo = options.cameras.is_empty();
    let count = if demo { 4 } else { options.cameras.len() };
    let (width, height) = if count <= 4 { (960, 540) } else { (1280, 720) };
    let pipeline = gst::Pipeline::new();
    let mixer = gst::ElementFactory::make(backend.compositor())
        .property("ignore-inactive-pads", true)
        .build()?;
    let sink_name = Backend::sink(options.headless);
    let sink = element(sink_name)?;
    let mut output_caps = gst::Caps::builder("video/x-raw")
        .field("width", width)
        .field("height", height)
        .field("framerate", gst::Fraction::new(options.grid_fps, 1))
        .build();
    if matches!(backend, Backend::D3d11) {
        output_caps
            .make_mut()
            .set_features(0, Some(gst::CapsFeatures::new(["memory:D3D11Memory"])));
    }
    let output = element("capsfilter")?;
    output.set_property("caps", output_caps);
    pipeline.add_many([&mixer, &output, &sink])?;
    if sink_name == "ximagesink" {
        let convert = element("videoconvert")?;
        pipeline.add(&convert)?;
        gst::Element::link_many([&mixer, &output, &convert, &sink])?;
    } else {
        gst::Element::link_many([&mixer, &output, &sink])?;
    }

    let frames = Arc::new(AtomicUsize::new(0));
    for (index, tile) in crate::layout::grid(count, width, height)
        .into_iter()
        .enumerate()
    {
        let pad = mixer
            .request_pad_simple("sink_%u")
            .context("Could not allocate grid tile")?;
        pad.set_property("xpos", tile.x);
        pad.set_property("ypos", tile.y);
        pad.set_property("width", tile.width);
        pad.set_property("height", tile.height);
        let frames = Arc::clone(&frames);
        pad.add_probe(gst::PadProbeType::BUFFER, move |_, _| {
            frames.fetch_add(1, Ordering::Relaxed);
            gst::PadProbeReturn::Remove
        });
        if demo {
            add_demo_source(&pipeline, &pad, index)?;
        } else {
            add_rtsp_source(&pipeline, pad, index, backend, &options)?;
        }
    }

    println!("Viewing {count} feeds using {backend:?} with {sink_name}. Press Ctrl+C to stop.");
    let result = play(&pipeline, options.duration, options.recording.is_some());
    let stopped = pipeline.set_state(gst::State::Null);
    result?;
    stopped.context("Could not stop GStreamer pipeline")?;
    let active = frames.load(Ordering::Relaxed);
    ensure!(
        active == count,
        "Received decoded video from {active} of {count} feeds"
    );
    println!("Received decoded video from all {active} feeds.");
    Ok(())
}

fn element(factory: &str) -> Result<gst::Element> {
    gst::ElementFactory::make(factory)
        .build()
        .with_context(|| format!("Required GStreamer element '{factory}' is unavailable"))
}

fn add_demo_source(pipeline: &gst::Pipeline, tile: &gst::Pad, index: usize) -> Result<()> {
    let source = gst::ElementFactory::make("videotestsrc")
        .property("is-live", true)
        .property_from_str(
            "pattern",
            ["ball", "smpte", "pinwheel", "zone-plate"][index],
        )
        .build()?;
    let caps = gst::Caps::builder("video/x-raw")
        .field("format", "NV12")
        .field("width", 480)
        .field("height", 270)
        .field("framerate", gst::Fraction::new(15, 1))
        .build();
    let filter = gst::ElementFactory::make("capsfilter")
        .property("caps", caps)
        .build()?;
    pipeline.add_many([&source, &filter])?;
    source.link(&filter)?;
    filter
        .static_pad("src")
        .context("Missing demo output pad")?
        .link(tile)?;
    Ok(())
}

fn add_rtsp_source(
    pipeline: &gst::Pipeline,
    tile: gst::Pad,
    index: usize,
    backend: Backend,
    options: &Options,
) -> Result<()> {
    let source = gst::ElementFactory::make("rtspsrc")
        .name(format!("camera-{}", index + 1))
        .property("location", &options.cameras[index])
        .property("latency", options.latency_ms)
        .property("tcp-timeout", 10_000_000u64)
        .property("drop-on-latency", options.recording.is_none())
        .property_from_str("protocols", "tcp")
        .build()?;
    let pipeline_weak = pipeline.downgrade();
    let recording = options.recording.clone();
    let attached = AtomicBool::new(false);
    source.connect("select-stream", false, |values| {
        let supported = values[2]
            .get::<gst::Caps>()
            .ok()
            .is_some_and(|caps| Codec::from_rtp(&caps).is_some());
        Some(supported.to_value())
    });
    source.connect_pad_added(move |source, pad| {
        let Some(caps) = pad.current_caps() else {
            return;
        };
        let Some(codec) = Codec::from_rtp(&caps) else {
            return;
        };
        let Some(pipeline) = pipeline_weak.upgrade() else {
            return;
        };
        if attached.swap(true, Ordering::AcqRel) {
            return;
        }
        if let Err(error) = attach_video(
            &pipeline,
            pad,
            &tile,
            backend,
            codec,
            recording.as_ref(),
            index,
        ) {
            gst::element_error!(
                source,
                gst::CoreError::Failed,
                ["Could not attach camera video: {error:#}"]
            );
        }
    });
    pipeline.add(&source)?;
    Ok(())
}

fn attach_video(
    pipeline: &gst::Pipeline,
    source: &gst::Pad,
    tile: &gst::Pad,
    backend: Backend,
    codec: Codec,
    recording: Option<&Recording>,
    index: usize,
) -> Result<()> {
    let (depay, parser, stream_format) = codec.elements();
    let depay = element(depay)?;
    let parser = element(parser)?;
    let decoder = element(backend.decoder(codec))?;
    if matches!(backend, Backend::Software) {
        decoder.set_property("max-threads", 2i32);
    }
    let preview = gst::ElementFactory::make("queue")
        .property("max-size-buffers", 2u32)
        .property("max-size-bytes", 0u32)
        .property("max-size-time", 0u64)
        .property_from_str("leaky", "downstream")
        .build()?;
    let mut elements = vec![
        depay.clone(),
        parser.clone(),
        decoder.clone(),
        preview.clone(),
    ];
    pipeline.add_many(&elements)?;
    depay.link(&parser)?;
    if let Some(config) = recording {
        let tee = element("tee")?;
        let queue = gst::ElementFactory::make("queue")
            .property("max-size-buffers", 0u32)
            .property("max-size-bytes", 8 * 1024 * 1024u32)
            .property("max-size-time", 2 * gst::ClockTime::SECOND.nseconds())
            .build()?;
        queue.connect("overrun", false, |values| {
            let queue = values[0]
                .get::<gst::Element>()
                .expect("queue signal sender");
            gst::element_error!(
                queue,
                gst::ResourceError::Write,
                ["Recording queue reached its limit"]
            );
            None
        });
        let directory = config
            .session
            .to_str()
            .context("Recording path must be valid Unicode")?;
        let location = PathBuf::from(directory.replace('%', "%%"))
            .join(format!("camera-{:02}-%05d.mp4", index + 1));
        let split = gst::ElementFactory::make("splitmuxsink")
            .property(
                "location",
                location
                    .to_str()
                    .context("Recording path must be valid Unicode")?,
            )
            .property(
                "max-size-time",
                config.seconds * gst::ClockTime::SECOND.nseconds(),
            )
            .build()?;
        let caps = gst::Caps::builder(if matches!(codec, Codec::H264) {
            "video/x-h264"
        } else {
            "video/x-h265"
        })
        .field("stream-format", stream_format)
        .field("alignment", "au")
        .build();
        let format = gst::ElementFactory::make("capsfilter")
            .property("caps", caps)
            .build()?;
        pipeline.add_many([&tee, &queue, &format, &split])?;
        gst::Element::link_many([&parser, &format, &tee])?;
        // A tee needs a queue on each branch so disk I/O and decode can run independently.
        let decode_input = gst::ElementFactory::make("queue")
            .property("max-size-buffers", 0u32)
            .property("max-size-bytes", 4 * 1024 * 1024u32)
            .property("max-size-time", gst::ClockTime::SECOND.nseconds())
            .build()?;
        pipeline.add(&decode_input)?;
        gst::Element::link_many([&tee, &decode_input, &decoder])?;
        tee.link(&queue)?;
        queue
            .static_pad("src")
            .context("Missing recording output pad")?
            .link(
                &split
                    .request_pad_simple("video")
                    .context("Missing MP4 video pad")?,
            )?;
        elements.extend([format, tee, decode_input, queue, split]);
    } else {
        parser.link(&decoder)?;
    }
    let memory = match backend {
        Backend::Software => None,
        Backend::D3d11 => Some("memory:D3D11Memory"),
        Backend::Vaapi => Some("memory:VAMemory"),
    };
    if let Some(memory) = memory {
        let caps = gst::Caps::builder("video/x-raw").features([memory]).build();
        decoder.link_filtered(&preview, &caps)?;
    } else {
        decoder.link(&preview)?;
    }
    preview
        .static_pad("src")
        .context("Missing preview output pad")?
        .link(tile)?;
    source.link(&depay.static_pad("sink").context("Missing RTP input pad")?)?;
    for element in elements.iter().rev() {
        element.sync_state_with_parent()?;
    }
    Ok(())
}

fn play(pipeline: &gst::Pipeline, duration: Option<Duration>, recording: bool) -> Result<()> {
    let stop = Arc::new(AtomicBool::new(false));
    let signal = Arc::clone(&stop);
    ctrlc::set_handler(move || signal.store(true, Ordering::Release))?;
    let bus = pipeline.bus().context("Missing GStreamer bus")?;
    pipeline.set_state(gst::State::Playing)?;
    let started = Instant::now();
    let mut draining = None;

    loop {
        if let Some(message) = bus.timed_pop(gst::ClockTime::from_mseconds(100)) {
            match message.view() {
                gst::MessageView::Eos(_) => return Ok(()),
                gst::MessageView::Error(error) => {
                    let failed = error
                        .src()
                        .map(|obj| obj.name().to_string())
                        .unwrap_or_default();
                    // RTSP failures may embed a URI. Keep the credentials in the sources file.
                    let detail = if failed.starts_with("camera-") {
                        "Check the camera URL, credentials, network, and stream codec".into()
                    } else {
                        error.error().to_string()
                    };
                    bail!("GStreamer error from {failed}: {detail}");
                }
                _ => {}
            }
        }
        if let Some(deadline) = draining {
            ensure!(
                Instant::now() < deadline,
                "Timed out finalizing the recording"
            );
        } else if stop.load(Ordering::Acquire)
            || duration.is_some_and(|time| started.elapsed() >= time)
        {
            if !recording {
                return Ok(());
            }
            ensure!(
                pipeline.send_event(gst::event::Eos::new()),
                "Could not request MP4 finalization"
            );
            draining = Some(Instant::now() + Duration::from_secs(10));
        }
    }
}
