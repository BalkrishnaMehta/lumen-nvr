use std::{
    collections::VecDeque,
    fs::File,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use chrono::{DateTime, Utc};
use gstreamer::{self as gst, prelude::*};
use gstreamer_app as app;
use gstreamer_rtsp::{self as rtsp, rtsp_message::RTSPMessage};
use gstreamer_video as video;
use serde::{Deserialize, Serialize};
use url::Url;
use uuid::Uuid;

pub struct Frame {
    pub width: usize,
    pub height: usize,
    pub rgba: Vec<u8>,
}

pub struct Player {
    pipeline: gst::Element,
    mailbox: Arc<Mutex<Mailbox>>,
    preview_size: gst::Element,
    preview_rate: gst::Element,
    stopping: bool,
    software_archive: bool,
    reset_scale: Option<Arc<AtomicBool>>,
    audio_tap: Arc<Mutex<AudioTap>>,
    pub paused: bool,
    pub start_at: Option<u64>,
}

const AUDIO_HZ: u64 = 48_000;
const AUDIO_FRAME_BYTES: usize = 4;
const PCM_QUEUE_BYTES: usize = AUDIO_HZ as usize * AUDIO_FRAME_BYTES / 4;

type AudioFeed = Arc<Mutex<VecDeque<u8>>>;

#[derive(Default)]
struct AudioTap {
    unmuted: bool,
    output: Option<AudioFeed>,
}

#[derive(Default)]
struct Mailbox {
    pending: Option<Frame>,
    spare: Vec<u8>,
    playback_rate: Option<f64>,
}

fn preview_caps(focus: bool, layout: usize) -> gst::Caps {
    let (width, height) = match (focus, layout) {
        (true, _) => (1920, 1080),
        (false, 16) => (384, 288),
        (false, 6 | 8) => (480, 360),
        (false, _) => (640, 480),
    };
    gst::Caps::builder("video/x-raw")
        .field("format", "RGBA")
        .field("width", gst::IntRange::new(1, width))
        .field("height", gst::IntRange::new(1, height))
        .field("pixel-aspect-ratio", gst::Fraction::new(1, 1))
        .build()
}

impl Player {
    #[cfg(test)]
    pub fn open(uri: Url) -> Result<Self> {
        Self::open_with_audio(uri, false)
    }

    pub fn open_with_audio(uri: Url, unmuted: bool) -> Result<Self> {
        #[cfg(windows)]
        {
            static DECODER_POLICY: std::sync::Once = std::sync::Once::new();
            DECODER_POLICY.call_once(|| {
                for feature in gst::Registry::get().features_by_plugin("d3d12") {
                    let name = feature.name();
                    if name.contains("h264") || name.contains("h265") {
                        feature.set_rank(gst::Rank::NONE);
                    }
                }
            });
        }
        let software_archive = uri.scheme() == "file";
        let dahua_archive = !software_archive && uri.path() == "/cam/playback";
        let reset_scale = dahua_archive.then(|| Arc::new(AtomicBool::new(false)));
        let is_live = !software_archive && !dahua_archive;
        let sink_bin = gst::parse::bin_from_description(
            concat!(
                "capsfilter caps=video/x-raw ! videorate name=preview_rate max-rate=30 drop-only=true ! ",
                "videoscale add-borders=false ! videoconvert ! capsfilter name=preview_size ! ",
                "queue name=preview_queue max-size-buffers=6 max-size-time=220000000 max-size-bytes=0 ! ",
                "appsink name=frames max-buffers=1 drop=true sync=true enable-last-sample=false wait-on-eos=false",
            ),
            true,
        ).context("Could not configure the preview pipeline")?;
        let sink = sink_bin
            .by_name("frames")
            .context("Missing preview frame sink")?
            .downcast::<app::AppSink>()
            .map_err(|_| anyhow::anyhow!("Invalid preview frame sink"))?;
        // Live RTSP is already paced by the RTP jitter buffer. Keep the sink
        // clock for archive playback so local files play at the selected speed.
        sink.set_sync(!is_live);
        if is_live {
            sink_bin
                .by_name("preview_queue")
                .context("Missing preview queue")?
                .set_property_from_str("leaky", "downstream");
        }
        let preview_size = sink_bin
            .by_name("preview_size")
            .context("Missing preview sizing filter")?;
        let preview_rate = sink_bin
            .by_name("preview_rate")
            .context("Missing preview rate filter")?;
        preview_size.set_property("caps", preview_caps(false, 4));
        let mailbox = Arc::new(Mutex::new(Mailbox::default()));
        let output = Arc::clone(&mailbox);
        sink.set_callbacks(
            app::AppSinkCallbacks::builder()
                .new_sample(move |sink| {
                    let sample = sink.pull_sample().map_err(|_| gst::FlowError::Eos)?;
                    let info =
                        video::VideoInfo::from_caps(sample.caps().ok_or(gst::FlowError::Error)?)
                            .map_err(|_| gst::FlowError::Error)?;
                    let pixels = sample
                        .buffer()
                        .ok_or(gst::FlowError::Error)?
                        .map_readable()
                        .map_err(|_| gst::FlowError::Error)?;
                    let width = info.width() as usize;
                    let height = info.height() as usize;
                    let stride =
                        usize::try_from(info.stride()[0]).map_err(|_| gst::FlowError::Error)?;
                    let offset = info.offset()[0];
                    let mut rgba = match output.lock() {
                        Ok(mut mailbox) => std::mem::take(&mut mailbox.spare),
                        Err(_) => return Err(gst::FlowError::Error),
                    };
                    rgba.clear();
                    rgba.reserve(width * height * 4);
                    for row in 0..height {
                        let first = offset + row * stride;
                        rgba.extend_from_slice(
                            pixels
                                .as_slice()
                                .get(first..first + width * 4)
                                .ok_or(gst::FlowError::Error)?,
                        );
                    }
                    if let Ok(mut mailbox) = output.lock() {
                        mailbox.playback_rate = sample
                            .segment()
                            .map(|segment| segment.rate() * segment.applied_rate());
                        let previous = mailbox.pending.replace(Frame {
                            width,
                            height,
                            rgba,
                        });
                        if let Some(previous) = previous {
                            mailbox.spare = previous.rgba;
                        }
                    } else {
                        return Err(gst::FlowError::Error);
                    }
                    Ok(gst::FlowSuccess::Ok)
                })
                .build(),
        );
        let audio_tap = Arc::new(Mutex::new(AudioTap {
            unmuted,
            output: None,
        }));
        let audio_sink = Self::audio_sink(Arc::clone(&audio_tap))?;
        let pipeline = gst::ElementFactory::make("playbin")
            .property("uri", uri.as_str())
            .property("video-sink", sink_bin.upcast::<gst::Element>())
            .property("audio-sink", audio_sink.upcast::<gst::Element>())
            .property("mute", !unmuted)
            .property_from_str("flags", playback_flags(!unmuted, software_archive))
            .build()?;
        let source_reset = reset_scale.clone();
        pipeline.connect("source-setup", false, move |values| {
            if let Ok(source) = values[1].get::<gst::Element>() {
                if source.has_property("protocols", None) {
                    source.set_property_from_str("protocols", "tcp");
                    source.set_property("latency", 220u32);
                    source.set_property("tcp-timeout", 8_000_000u64);
                    if let Some(reset) = source_reset.clone() {
                        source.connect("before-send", false, move |values| {
                            if let Ok(request) = values[1].get::<&RTSPMessage>() {
                                set_dahua_play_scale(request, &reset);
                            }
                            Some(true.to_value())
                        });
                    }
                }
            }
            None
        });
        pipeline.set_state(gst::State::Playing)?;
        Ok(Self {
            pipeline,
            mailbox,
            preview_size,
            preview_rate,
            stopping: false,
            software_archive,
            reset_scale,
            audio_tap,
            paused: false,
            start_at: None,
        })
    }

    fn audio_sink(tap: Arc<Mutex<AudioTap>>) -> Result<gst::Bin> {
        let output = if cfg!(test) {
            "fakesink sync=true"
        } else {
            "autoaudiosink"
        };
        let bin = gst::parse::bin_from_description(&format!(concat!(
            "audioconvert ! scaletempo ! audioresample ! audioconvert ! volume ! ",
            "audio/x-raw,format=S16LE,layout=interleaved,rate=48000,channels=2 ! tee name=pcm ",
            "pcm. ! queue ! {} ",
            "pcm. ! queue leaky=downstream max-size-buffers=8 max-size-time=0 max-size-bytes=0 ! ",
            "appsink name=record_pcm sync=true max-buffers=2 drop=true enable-last-sample=false wait-on-eos=false",
        ), output), true).context("Could not configure camera audio")?;
        let sink = bin
            .by_name("record_pcm")
            .context("Missing audio capture sink")?
            .downcast::<app::AppSink>()
            .map_err(|_| anyhow::anyhow!("Invalid audio capture sink"))?;
        sink.set_callbacks(
            app::AppSinkCallbacks::builder()
                .new_sample(move |sink| {
                    let sample = sink.pull_sample().map_err(|_| gst::FlowError::Eos)?;
                    if let Ok(tap) = tap.lock()
                        && tap.unmuted
                        && let Some(output) = &tap.output
                        && let Some(buffer) = sample.buffer()
                        && let Ok(data) = buffer.map_readable()
                        && let Ok(mut queued) = output.lock()
                    {
                        let bytes = data.as_slice();
                        let bytes = &bytes[bytes.len().saturating_sub(PCM_QUEUE_BYTES)..];
                        let discard = (queued.len() + bytes.len()).saturating_sub(PCM_QUEUE_BYTES);
                        queued.drain(..discard);
                        queued.extend(bytes.iter().copied());
                    }
                    Ok(gst::FlowSuccess::Ok)
                })
                .build(),
        );
        Ok(bin)
    }

    pub fn take_frame(&self) -> Option<Frame> {
        self.mailbox.lock().ok()?.pending.take()
    }

    pub fn recycle_frame(&self, frame: Frame) {
        if let Ok(mut mailbox) = self.mailbox.lock() {
            mailbox.spare = frame.rgba;
        }
    }

    pub fn set_preview(&self, focus: bool, layout: usize) {
        self.preview_rate
            .set_property("max-rate", if focus { 60i32 } else { 30i32 });
        self.preview_size
            .set_property("caps", preview_caps(focus, layout));
    }

    pub fn stop_async(mut self) {
        self.stopping = true;
        self.pipeline.call_async(|pipeline| {
            let _ = pipeline.set_state(gst::State::Null);
        });
    }

    pub fn pause(&mut self, pause: bool) -> Result<()> {
        self.pipeline.set_state(if pause {
            gst::State::Paused
        } else {
            gst::State::Playing
        })?;
        self.paused = pause;
        Ok(())
    }

    pub fn mute(&self, muted: bool) {
        if let Ok(mut tap) = self.audio_tap.lock() {
            tap.unmuted = !muted;
            if muted
                && let Some(output) = &tap.output
                && let Ok(mut queued) = output.lock()
            {
                queued.clear();
            }
        }
        self.pipeline
            .set_property_from_str("flags", playback_flags(muted, self.software_archive));
        self.pipeline.set_property("mute", muted);
    }

    pub fn detach_playback_audio(&self) {
        if let Ok(mut tap) = self.audio_tap.lock() {
            tap.output = None;
        }
    }

    pub fn seek(&self, start: u64, speed: f64) -> Result<()> {
        if let Some(reset) = &self.reset_scale {
            reset.store(
                speed == 1.0 && self.playback_rate() != 1.0,
                Ordering::Release,
            );
        }
        let result = self
            .pipeline
            .seek(
                speed,
                gst::SeekFlags::FLUSH | gst::SeekFlags::KEY_UNIT,
                gst::SeekType::Set,
                gst::ClockTime::from_mseconds(start),
                gst::SeekType::None,
                gst::ClockTime::NONE,
            )
            .context("This stream does not support the requested position or speed");
        if result.is_err()
            && let Some(reset) = &self.reset_scale
        {
            reset.store(false, Ordering::Release);
        }
        result
    }

    pub fn position(&self) -> u64 {
        self.pipeline
            .query_position::<gst::ClockTime>()
            .map_or(0, |value| value.mseconds())
    }

    pub fn source_resolution(&self) -> Option<(u32, u32)> {
        let sink = self.pipeline.property::<gst::Element>("video-sink");
        let caps = sink.static_pad("sink")?.current_caps()?;
        let info = video::VideoInfo::from_caps(&caps).ok()?;
        Some((info.width(), info.height()))
    }

    pub fn playback_rate(&self) -> f64 {
        self.mailbox
            .lock()
            .ok()
            .and_then(|mailbox| mailbox.playback_rate)
            .unwrap_or(1.0)
    }

    pub fn poll(&mut self) -> Option<&'static str> {
        let bus = self.pipeline.bus()?;
        while let Some(message) = bus.pop() {
            match message.view() {
                gst::MessageView::Error(_) => {
                    return Some("Stream unavailable. Check access, credentials, and codec.");
                }
                gst::MessageView::Eos(_) => return Some("End of stream"),
                gst::MessageView::AsyncDone(_) => {
                    if let Some(offset) = self.start_at.take() {
                        if self.seek(offset, 1.0).is_err() {
                            return Some("Could not seek inside this recording");
                        }
                    }
                }
                _ => {}
            }
        }
        None
    }
}

fn set_dahua_play_scale(request: &RTSPMessage, reset: &AtomicBool) {
    use gst::glib::translate::ToGlibPtr;
    use rtsp::ffi as sys;

    // Dahua uses RTSP Scale for content speed. GStreamer 1.x normally sends
    // Speed for forward seeks, which only asks the server to deliver data faster.
    // The request is alive for the duration of the synchronous before-send signal.
    unsafe {
        let message = request.to_glib_none().0;
        let mut method = sys::GST_RTSP_INVALID;
        if sys::gst_rtsp_message_parse_request(
            message,
            &mut method,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        ) != sys::GST_RTSP_OK
            || method != sys::GST_RTSP_PLAY
        {
            return;
        }
        let mut value = std::ptr::null_mut();
        let scale =
            if sys::gst_rtsp_message_get_header(message, sys::GST_RTSP_HDR_SPEED, &mut value, 0)
                == sys::GST_RTSP_OK
                && !value.is_null()
            {
                std::ffi::CStr::from_ptr(value)
                    .to_string_lossy()
                    .into_owned()
            } else if reset.swap(false, Ordering::AcqRel) {
                String::from("1")
            } else {
                return;
            };
        sys::gst_rtsp_message_remove_header(message, sys::GST_RTSP_HDR_SPEED, 0);
        sys::gst_rtsp_message_remove_header(message, sys::GST_RTSP_HDR_SCALE, 0);
        request.add_header(rtsp::RTSPHeaderField::Scale, &scale);
    }
}

fn playback_flags(muted: bool, software: bool) -> &'static str {
    match (muted, software) {
        (true, false) => "video",
        (false, false) => "video+audio",
        (true, true) => "video+force-sw-decoders",
        (false, true) => "video+audio+force-sw-decoders",
    }
}

impl Drop for Player {
    fn drop(&mut self) {
        if !self.stopping {
            let _ = self.pipeline.set_state(gst::State::Null);
        }
    }
}

pub fn snapshot(frame: &Frame, directory: &Path) -> Result<PathBuf> {
    std::fs::create_dir_all(directory)?;
    let path = directory.join(format!("snapshot-{}.png", Uuid::new_v4()));
    let mut encoder = png::Encoder::new(
        File::create(&path)?,
        frame.width as u32,
        frame.height as u32,
    );
    encoder.set_color(png::ColorType::Rgba);
    encoder.set_depth(png::BitDepth::Eight);
    encoder.write_header()?.write_image_data(&frame.rgba)?;
    Ok(path)
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Clip {
    pub device: Uuid,
    pub channel: u16,
    pub path: PathBuf,
    pub start: DateTime<Utc>,
    pub end: DateTime<Utc>,
}

pub struct Recorder {
    pipeline: gst::Pipeline,
    clip: Clip,
    draining: Option<Instant>,
    capture: Option<PlaybackCapture>,
    audio_muted: Arc<AtomicBool>,
}

struct PlaybackCapture {
    source: app::AppSrc,
    size: (usize, usize),
    started: Instant,
    audio: Option<CaptureAudio>,
}

struct CaptureAudio {
    source: app::AppSrc,
    samples: AudioFeed,
    sent_frames: u64,
}

impl CaptureAudio {
    fn new(pipeline: &gst::Pipeline, mux: &gst::Element) -> Result<Self> {
        let source = app::AppSrc::builder()
            .is_live(true)
            .format(gst::Format::Time)
            .max_bytes((PCM_QUEUE_BYTES * 4) as u64)
            .caps(
                &gst::Caps::builder("audio/x-raw")
                    .field("format", "S16LE")
                    .field("layout", "interleaved")
                    .field("rate", AUDIO_HZ as i32)
                    .field("channels", 2i32)
                    .build(),
            )
            .build();
        pipeline.add(&source)?;
        let sink = mux_audio(pipeline, mux, false)?;
        source
            .static_pad("src")
            .context("Missing playback audio output")?
            .link(&sink)?;
        Ok(Self {
            source,
            samples: AudioFeed::default(),
            sent_frames: 0,
        })
    }

    fn push_until(&mut self, time: gst::ClockTime, muted: bool) -> Result<()> {
        let target = time.nseconds() * AUDIO_HZ / 1_000_000_000;
        let start = self.sent_frames.max(target.saturating_sub(AUDIO_HZ / 4));
        let frames = target.saturating_sub(start);
        if frames == 0 || self.source.current_level_bytes() >= (PCM_QUEUE_BYTES * 3) as u64 {
            return Ok(());
        }
        let bytes = frames as usize * AUDIO_FRAME_BYTES;
        // Keep a continuous mux input if the source has no audio or playback is muted.
        let mut pcm = Vec::with_capacity(bytes);
        if !muted && let Ok(mut samples) = self.samples.lock() {
            let count = samples.len().min(bytes);
            pcm.extend(samples.drain(..count));
        }
        pcm.resize(bytes, 0);
        let mut buffer = gst::Buffer::from_mut_slice(pcm);
        let packet = buffer
            .get_mut()
            .context("Could not prepare recorded audio")?;
        let pts = gst::ClockTime::from_nseconds(start * 1_000_000_000 / AUDIO_HZ);
        packet.set_pts(pts);
        packet.set_duration(gst::ClockTime::from_nseconds(target * 1_000_000_000 / AUDIO_HZ) - pts);
        if start != self.sent_frames {
            packet.set_flags(gst::BufferFlags::DISCONT);
        }
        self.source.push_buffer(buffer)?;
        self.sent_frames = target;
        Ok(())
    }
}

const CAPTURE_QUEUE_BYTES: u64 = 16 * 1024 * 1024;

fn rtp_audio(caps: &gst::Caps) -> bool {
    caps.structure(0)
        .is_some_and(|rtp| rtp.get::<&str>("media").ok() == Some("audio"))
}

fn mux_audio(pipeline: &gst::Pipeline, mux: &gst::Element, muted: bool) -> Result<gst::Pad> {
    let encoder = ["avenc_aac", "voaacenc", "mfaacenc"]
        .into_iter()
        .find(|name| gst::ElementFactory::find(name).is_some())
        .context("Recording audio needs a GStreamer AAC encoder")?;
    let bin = gst::parse::bin_from_description(
        &format!(
            "queue ! audioconvert ! audioresample ! volume name=record-audio-volume mute={muted} \
         ! {encoder} ! aacparse ! queue",
        ),
        true,
    )?;
    pipeline.add(&bin)?;
    bin.static_pad("src")
        .context("Missing recorder audio output")?
        .link(
            &mux.request_pad_simple("audio_%u")
                .context("Missing MP4 audio input")?,
        )?;
    bin.sync_state_with_parent()?;
    bin.static_pad("sink")
        .context("Missing recorder audio input")
}

fn attach_live_audio(pipeline: &gst::Pipeline, mux: &gst::Element, muted: bool) -> Result<()> {
    let sink = mux_audio(pipeline, mux, muted)?;
    let decoder = gst::ElementFactory::make("decodebin")
        .name("record-audio-input")
        .build()?;
    decoder.connect_pad_added(move |source, pad| {
        if pad.link(&sink).is_err() {
            gst::element_error!(
                source,
                gst::CoreError::Failed,
                ["Could not decode the camera audio stream"]
            );
        }
    });
    pipeline.add(&decoder)?;
    decoder.sync_state_with_parent()?;
    Ok(())
}

impl Recorder {
    pub fn start(
        uri: Url,
        directory: &Path,
        device: Uuid,
        channel: u16,
        include_audio: bool,
    ) -> Result<Self> {
        std::fs::create_dir_all(directory)?;
        let path = directory.join(format!("channel-{channel}-{}.mp4", Uuid::new_v4()));
        let pipeline = gst::Pipeline::new();
        let source = gst::ElementFactory::make("rtspsrc")
            .property("location", uri.as_str())
            .property("latency", 250u32)
            .property("tcp-timeout", 8_000_000u64)
            .property_from_str("protocols", "tcp")
            .build()?;
        let mux = gst::ElementFactory::make("mp4mux").build()?;
        let sink = gst::ElementFactory::make("filesink")
            .property(
                "location",
                path.to_str()
                    .context("Recording directory must use Unicode")?,
            )
            .property("sync", false)
            .build()?;
        pipeline.add_many([&source, &mux, &sink])?;
        mux.link(&sink)?;
        // Reserve video before receiving RTP since audio can arrive first.
        let video_input = mux
            .request_pad_simple("video_%u")
            .context("Missing MP4 video input")?;
        let audio_muted = Arc::new(AtomicBool::new(!include_audio));
        let source_muted = Arc::clone(&audio_muted);
        let selector_pipeline = pipeline.downgrade();
        let selector_mux = mux.clone();
        let weak = pipeline.downgrade();
        source.connect("select-stream", false, move |values| {
            let select = || {
                let Ok(caps) = values[2].get::<gst::Caps>() else {
                    return false;
                };
                if crate::media::Codec::from_rtp(&caps).is_some() {
                    return true;
                }
                if !include_audio || !rtp_audio(&caps) {
                    return false;
                }
                let (Some(pipeline), Ok(source)) =
                    (selector_pipeline.upgrade(), values[0].get::<gst::Element>())
                else {
                    return false;
                };
                if pipeline.by_name("record-audio-input").is_some() {
                    return false;
                }
                if attach_live_audio(
                    &pipeline,
                    &selector_mux,
                    source_muted.load(Ordering::Acquire),
                )
                .is_err()
                {
                    gst::element_error!(
                        &source,
                        gst::CoreError::Failed,
                        ["Could not configure the camera audio recorder"]
                    );
                    return false;
                }
                true
            };
            Some(select().to_value())
        });
        source.connect_pad_added(move |source, pad| {
            let (Some(caps), Some(pipeline)) = (pad.current_caps(), weak.upgrade()) else {
                return;
            };
            if rtp_audio(&caps) {
                if let Some(sink) = pipeline
                    .by_name("record-audio-input")
                    .and_then(|input| input.static_pad("sink"))
                    && pad.link(&sink).is_err()
                {
                    gst::element_error!(
                        source,
                        gst::CoreError::Failed,
                        ["Could not connect the camera audio stream"]
                    );
                }
                return;
            }
            let Some(codec) = crate::media::Codec::from_rtp(&caps) else {
                return;
            };
            let attach = || -> Result<()> {
                let (depay, parser, _) = codec.elements();
                let depay = gst::ElementFactory::make(depay).build()?;
                let parser = gst::ElementFactory::make(parser).build()?;
                let queue = gst::ElementFactory::make("queue")
                    .property("max-size-bytes", 4_194_304u32)
                    .property("max-size-time", 2_000_000_000u64)
                    .build()?;
                pipeline.add_many([&depay, &parser, &queue])?;
                gst::Element::link_many([&depay, &parser, &queue])?;
                queue
                    .static_pad("src")
                    .context("Missing recorder queue output")?
                    .link(&video_input)?;
                for element in [&queue, &parser, &depay] {
                    element.sync_state_with_parent()?;
                }
                pad.link(
                    &depay
                        .static_pad("sink")
                        .context("Missing recorder RTP input")?,
                )?;
                Ok(())
            };
            if attach().is_err() {
                gst::element_error!(
                    source,
                    gst::CoreError::Failed,
                    ["Could not attach the MP4 recorder"]
                );
            }
        });
        Self::start_pipeline(pipeline, path, device, channel, None, audio_muted)
    }

    pub fn capture_playback(
        first: &Frame,
        directory: &Path,
        device: Uuid,
        channel: u16,
        include_audio: bool,
    ) -> Result<Self> {
        std::fs::create_dir_all(directory)?;
        let path = directory.join(format!("playback-{channel}-{}.mp4", Uuid::new_v4()));
        let pipeline = gst::Pipeline::new();
        let source = app::AppSrc::builder()
            .is_live(true)
            .format(gst::Format::Time)
            .max_bytes(CAPTURE_QUEUE_BYTES)
            .build();
        source.set_caps(Some(&Self::capture_caps(first)));
        let convert = gst::ElementFactory::make("videoconvertscale").build()?;
        let format = gst::ElementFactory::make("capsfilter")
            .property(
                "caps",
                gst::Caps::builder("video/x-raw")
                    .field("format", "I420")
                    .field("width", first.width.next_multiple_of(2) as i32)
                    .field("height", first.height.next_multiple_of(2) as i32)
                    .build(),
            )
            .build()?;
        let encoder = gst::ElementFactory::make("x264enc")
            .property_from_str("tune", "zerolatency")
            .property_from_str("speed-preset", "ultrafast")
            .build()
            .or_else(|_| gst::ElementFactory::make("openh264enc").build())
            .context("Playback capture needs a GStreamer H.264 encoder (x264 or OpenH264)")?;
        let parser = gst::ElementFactory::make("h264parse").build()?;
        let mux = gst::ElementFactory::make("mp4mux").build()?;
        let sink = gst::ElementFactory::make("filesink")
            .property(
                "location",
                path.to_str()
                    .context("Recording directory must use Unicode")?,
            )
            .property("sync", false)
            .build()?;
        let elements = [
            source.upcast_ref(),
            &convert,
            &format,
            &encoder,
            &parser,
            &mux,
            &sink,
        ];
        pipeline.add_many(elements)?;
        gst::Element::link_many(elements)?;
        let audio = include_audio
            .then(|| CaptureAudio::new(&pipeline, &mux))
            .transpose()?;
        Self::start_pipeline(
            pipeline,
            path,
            device,
            channel,
            Some(PlaybackCapture {
                source,
                size: (first.width, first.height),
                started: Instant::now(),
                audio,
            }),
            Arc::new(AtomicBool::new(!include_audio)),
        )
    }

    fn capture_caps(frame: &Frame) -> gst::Caps {
        gst::Caps::builder("video/x-raw")
            .field("format", "RGBA")
            .field("width", frame.width as i32)
            .field("height", frame.height as i32)
            .field("framerate", gst::Fraction::new(30, 1))
            .build()
    }

    pub fn is_playback_capture(&self) -> bool {
        self.capture.is_some()
    }

    pub fn attach_playback_audio(&self, player: &Player) {
        if let Some(audio) = self
            .capture
            .as_ref()
            .and_then(|capture| capture.audio.as_ref())
            && let Ok(mut tap) = player.audio_tap.lock()
        {
            tap.output = Some(Arc::clone(&audio.samples));
        }
    }

    pub fn mute_audio(&self, muted: bool) {
        self.audio_muted.store(muted, Ordering::Release);
        if let Some(volume) = self.pipeline.by_name("record-audio-volume") {
            volume.set_property("mute", muted);
        }
    }

    pub fn push_frame(&mut self, frame: &Frame) -> Result<()> {
        if self.draining.is_some() {
            return Ok(());
        }
        let Some(capture) = &mut self.capture else {
            return Ok(());
        };
        let pts = gst::ClockTime::from_nseconds(capture.started.elapsed().as_nanos() as u64);
        if let Some(audio) = &mut capture.audio {
            audio.push_until(pts, self.audio_muted.load(Ordering::Acquire))?;
        }
        if capture.source.current_level_bytes() + frame.rgba.len() as u64 > CAPTURE_QUEUE_BYTES {
            return Ok(());
        }
        let size = (frame.width, frame.height);
        if capture.size != size {
            capture.source.set_caps(Some(&Self::capture_caps(frame)));
            capture.size = size;
        }
        let mut buffer = gst::Buffer::from_mut_slice(frame.rgba.clone());
        let packet = buffer
            .get_mut()
            .context("Could not prepare a capture frame")?;
        packet.set_pts(pts);
        packet.set_duration(gst::ClockTime::from_nseconds(1_000_000_000 / 30));
        capture.source.push_buffer(buffer)?;
        Ok(())
    }

    fn start_pipeline(
        pipeline: gst::Pipeline,
        path: PathBuf,
        device: Uuid,
        channel: u16,
        capture: Option<PlaybackCapture>,
        audio_muted: Arc<AtomicBool>,
    ) -> Result<Self> {
        pipeline.set_state(gst::State::Playing)?;
        let start = Utc::now();
        Ok(Self {
            pipeline,
            clip: Clip {
                device,
                channel,
                path,
                start,
                end: start,
            },
            draining: None,
            capture,
            audio_muted,
        })
    }

    pub fn stop(&mut self) -> Result<()> {
        if self.draining.is_none() {
            if let Some(capture) = &self.capture {
                if let Some(audio) = &capture.audio {
                    audio.source.end_of_stream()?;
                }
                capture.source.end_of_stream()?;
            } else {
                ensure!(
                    self.pipeline.send_event(gst::event::Eos::new()),
                    "Could not finalize recording"
                );
            }
            self.clip.end = Utc::now();
            self.draining = Some(Instant::now());
        }
        Ok(())
    }

    pub fn poll(&self) -> Option<Result<Clip>> {
        let bus = self.pipeline.bus()?;
        while let Some(message) = bus.pop() {
            match message.view() {
                gst::MessageView::Eos(_) => {
                    let mut clip = self.clip.clone();
                    if clip.end == clip.start {
                        clip.end = Utc::now();
                    }
                    if clip
                        .path
                        .metadata()
                        .is_ok_and(|metadata| metadata.len() > 1024)
                    {
                        return Some(Ok(clip));
                    }
                    return Some(Err(anyhow::anyhow!("The recording contains no video")));
                }
                gst::MessageView::Error(_) => {
                    return Some(Err(anyhow::anyhow!(
                        "The camera recording stopped unexpectedly"
                    )));
                }
                _ => {}
            }
        }
        if self
            .draining
            .is_some_and(|started| started.elapsed() > Duration::from_secs(8))
        {
            return Some(Err(anyhow::anyhow!("Timed out finalizing the recording")));
        }
        None
    }
}

impl Drop for Recorder {
    fn drop(&mut self) {
        let _ = self.pipeline.set_state(gst::State::Null);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[ignore = "requires the H.264 and G.711 RTSP fixture"]
    fn records_camera_audio_when_unmuted() -> Result<()> {
        gst::init()?;
        let uri = Url::parse(&std::env::var("NVR_TEST_AUDIO_RTSP")?)?;
        let directory = PathBuf::from(
            std::env::var_os("NVR_TEST_OUTPUT").context("Set the test output folder")?,
        );
        let device = Uuid::new_v4();
        let mut live = Recorder::start(uri.clone(), &directory, device, 1, true)?;
        let mut muted = Recorder::start(uri, &directory, device, 1, false)?;
        std::thread::sleep(Duration::from_millis(3800));
        let live = finished_recording(&mut live)?;
        let muted = finished_recording(&mut muted)?;
        assert!(recorded_audio(&live, true)?);
        assert!(!recorded_audio(&muted, false)?);

        let mut playback = Player::open_with_audio(file_uri(&live)?, true)?;
        let first = frame_from(&mut playback)?;
        let mut capture = Recorder::capture_playback(&first, &directory, device, 1, true)?;
        capture.attach_playback_audio(&playback);
        let until = Instant::now() + Duration::from_millis(1700);
        while Instant::now() < until {
            capture.push_frame(&frame_from(&mut playback)?)?;
        }
        let capture = finished_recording(&mut capture)?;
        assert!(recorded_audio(&capture, true)?);
        Ok(())
    }

    fn finished_recording(recorder: &mut Recorder) -> Result<Clip> {
        recorder.stop()?;
        let until = Instant::now() + Duration::from_secs(9);
        loop {
            if let Some(clip) = recorder.poll() {
                return clip;
            }
            ensure!(Instant::now() < until, "Recording did not finalize");
            std::thread::sleep(Duration::from_millis(30));
        }
    }

    fn file_uri(clip: &Clip) -> Result<Url> {
        Url::from_file_path(std::fs::canonicalize(&clip.path)?)
            .map_err(|_| anyhow::anyhow!("Could not open the test recording"))
    }

    fn recorded_audio(clip: &Clip, expect_audio: bool) -> Result<bool> {
        let mut player = Player::open_with_audio(file_uri(clip)?, true)?;
        let samples = AudioFeed::default();
        player.audio_tap.lock().unwrap().output = Some(Arc::clone(&samples));
        frame_from(&mut player)?;
        let audio_tracks = player.pipeline.property::<i32>("n-audio");
        if !expect_audio {
            return Ok(audio_tracks != 0);
        }
        ensure!(
            audio_tracks == 1,
            "Expected a camera audio track in {}",
            clip.path.display()
        );
        let until = Instant::now() + Duration::from_millis(1300);
        while Instant::now() < until {
            let samples = samples.lock().unwrap();
            if samples
                .iter()
                .copied()
                .step_by(2)
                .zip(samples.iter().copied().skip(1).step_by(2))
                .any(|(low, high)| i16::from_le_bytes([low, high]).unsigned_abs() > 256)
            {
                return Ok(true);
            }
            drop(samples);
            std::thread::sleep(Duration::from_millis(20));
        }
        Ok(false)
    }

    #[test]
    #[ignore = "requires a saved Dahua recorder with archived footage"]
    fn dahua_recorder_delivers_archive_frames() -> Result<()> {
        gst::init()?;
        let host = std::env::var("NVR_ARCHIVE_TEST_HOST")?;
        let device = crate::devices::Settings::load()?
            .devices
            .into_iter()
            .find(|device| device.mode == crate::devices::Mode::Dahua && device.address == host)
            .context("No saved Dahua recorder at the requested address")?;
        let camera = device
            .cameras
            .iter()
            .find(|camera| camera.channel == 3)
            .context("The recorder has no channel 3")?;
        let date = chrono::Local::now().date_naive();
        let password = device.password()?;
        let ranges = crate::devices::dahua_archive_day(&device, camera.channel, date, &password)?;
        if let Ok(historical) = std::env::var("NVR_ARCHIVE_TEST_DATE") {
            let day = chrono::NaiveDate::parse_from_str(&historical, "%Y-%m-%d")?;
            let previous =
                crate::devices::dahua_archive_day(&device, camera.channel, day, &password)?;
            let first = previous.first().context("No historical archive entries")?;
            let last = previous
                .iter()
                .map(|range| range.end)
                .max()
                .unwrap_or(first.end);
            println!(
                "Historical coverage on {day}: {} entries, {} to {last}",
                previous.len(),
                first.start
            );
            let start = day.and_hms_opt(5, 30, 8).context("Invalid test time")?;
            let mut player = Player::open(device.replay(camera, start, &password)?)?;
            frame_from(&mut player).context("Replaying historical footage at 05:30:08")?;
        }
        let range = ranges.first().context("No archived footage today")?;
        let point = range.start + chrono::Duration::seconds(3);
        println!(
            "Channel {} reported {} ranges, requesting footage at {point}",
            camera.channel,
            ranges.len()
        );
        let mut player = Player::open(device.replay(camera, point, &password)?)?;
        frame_from(&mut player).context("Waiting for a decoded frame from the recorder")?;
        if std::env::var_os("NVR_LIVE_TEST_QUALITY").is_some() {
            player.stop_async();
            for quality in [
                crate::devices::StreamQuality::Sd,
                crate::devices::StreamQuality::Hd,
            ] {
                let mut live =
                    Player::open(device.live_stream(camera, &password, Some(quality))?)?;
                frame_from(&mut live)?;
                let (width, height) = live
                    .source_resolution()
                    .context("Live stream has no decoded video caps")?;
                println!(
                    "Channel {} {} profile is {width}×{height}",
                    camera.channel,
                    quality.label()
                );
                live.stop_async();
            }
        }
        Ok(())
    }

    #[test]
    #[ignore = "requires an H.264/H.265 RTSP fixture"]
    fn desktop_player_captures_and_replays_local_video() -> Result<()> {
        gst::init()?;
        let fixtures = std::env::var("NVR_TEST_RTSP")?;
        let output =
            std::env::var_os("NVR_TEST_OUTPUT").context("Set the integration output folder")?;
        let directory = PathBuf::from(output);
        for (channel, source) in fixtures.split_whitespace().enumerate() {
            let uri = Url::parse(source)?;
            let mut player = Player::open(uri.clone())?;
            let mut recorder =
                Recorder::start(uri, &directory, Uuid::new_v4(), channel as u16 + 1, false)?;
            let frame = frame_from(&mut player)?;
            assert_eq!(frame.width * 9, frame.height * 16);
            assert!(frame.width <= 640 && frame.height <= 480);
            assert!(snapshot(&frame, &directory)?.metadata()?.len() > 500);
            if std::env::var_os("NVR_TEST_30FPS").is_some() {
                std::thread::sleep(Duration::from_millis(600));
                let clock = Instant::now();
                let mut frames = 0;
                while clock.elapsed() < Duration::from_secs(2) {
                    if let Some(error) = player.poll() {
                        anyhow::bail!("{error}");
                    }
                    if let Some(frame) = player.take_frame() {
                        player.recycle_frame(frame);
                        frames += 1;
                    }
                    std::thread::sleep(Duration::from_millis(4));
                }
                let delivered = player.preview_rate.property::<u64>("out");
                assert!(
                    frames >= 48,
                    "Only {frames} frames in two seconds (rate element produced {delivered} frames since start)"
                );
                println!("Received {frames} desktop preview frames in two seconds");
            }
            player.set_preview(true, 4);
            frame_from(&mut player)?;
            player.set_preview(false, 16);
            frame_from(&mut player)?;
            std::thread::sleep(Duration::from_millis(2300));
            recorder.stop()?;
            let until = Instant::now() + Duration::from_secs(9);
            let clip = loop {
                if let Some(clip) = recorder.poll() {
                    break clip?;
                }
                ensure!(
                    Instant::now() < until,
                    "Recorder did not publish a finalized MP4"
                );
                std::thread::sleep(Duration::from_millis(30));
            };
            let uri = Url::from_file_path(std::fs::canonicalize(&clip.path)?)
                .expect("fixture produced a file");
            let mut playback = Player::open(uri.clone())?;
            frame_from(&mut playback)?;
            playback.pause(true)?;
            playback.seek(0, 2.0)?;
            playback.pause(false)?;
            frame_from(&mut playback).context("Playback at 2×")?;
            playback.stop_async();
            let mut playback = Player::open(uri)?;
            let first = frame_from(&mut playback).context("Opening source for playback capture")?;
            let mut capture =
                Recorder::capture_playback(&first, &directory, clip.device, clip.channel, false)?;
            for _ in 0..12 {
                let frame =
                    frame_from(&mut playback).context("Reading frames for playback capture")?;
                capture.push_frame(&frame)?;
            }
            capture.stop()?;
            let until = Instant::now() + Duration::from_secs(5);
            let captured = loop {
                if let Some(clip) = capture.poll() {
                    break clip?;
                }
                ensure!(Instant::now() < until, "Playback capture did not finalize");
                std::thread::sleep(Duration::from_millis(20));
            };
            let uri = Url::from_file_path(std::fs::canonicalize(&captured.path)?)
                .expect("capture produced a file");
            let mut captured_player = Player::open(uri)?;
            let captured_frame =
                frame_from(&mut captured_player).context("Replaying the captured MP4")?;
            assert_eq!(
                (captured_frame.width, captured_frame.height),
                (first.width, first.height)
            );
        }
        Ok(())
    }

    #[test]
    #[ignore = "requires a local MP4 fixture of at least 15 seconds"]
    fn local_archive_changes_playback_speed() -> Result<()> {
        gst::init()?;
        let file =
            std::env::var_os("NVR_TEST_LOCAL_SPEED_FILE").context("Set the local MP4 fixture")?;
        let uri = Url::from_file_path(std::fs::canonicalize(file)?)
            .map_err(|_| anyhow::anyhow!("Invalid fixture path"))?;
        for rate in [1.0, 2.0, 4.0, 8.0] {
            let mut playback = Player::open(uri.clone())?;
            frame_from(&mut playback)?;
            if rate != 1.0 {
                playback.seek(0, rate)?;
            }
            let until = Instant::now() + Duration::from_secs(2);
            loop {
                frame_from(&mut playback)?;
                if (playback.playback_rate() - rate).abs() < 0.01 {
                    break;
                }
                ensure!(
                    Instant::now() < until,
                    "Local playback did not apply {rate}×"
                );
            }
            let position = playback.position();
            let wall = Instant::now();
            while wall.elapsed() < Duration::from_millis(1100) {
                frame_from(&mut playback)?;
            }
            let advance = playback.position().saturating_sub(position) as f64 / 1000.0;
            let measured = advance / wall.elapsed().as_secs_f64();
            println!("{rate}× local playback measured {measured:.2}×");
            assert!((measured - rate).abs() < 0.3 * rate);
        }
        Ok(())
    }

    fn frame_from(player: &mut Player) -> Result<Frame> {
        let until = Instant::now() + Duration::from_secs(12);
        loop {
            if let Some(error) = player.poll() {
                anyhow::bail!("{error}");
            }
            if let Some(frame) = player.take_frame() {
                return Ok(frame);
            }
            ensure!(
                Instant::now() < until,
                "No frames reached the desktop preview"
            );
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}
