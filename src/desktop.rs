use std::{
    collections::{HashMap, HashSet},
    sync::mpsc::{self, Receiver, Sender},
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use chrono::{Datelike, Local, NaiveDate, TimeZone, Timelike, Utc};
use eframe::egui::{self, Color32, RichText, Sense, Stroke, Vec2};
use url::Url;
use uuid::Uuid;

use crate::{
    devices::{self, Camera, Device, Discovery, Mode, Settings, Setup, StreamQuality},
    player::{self, Frame, Player, Recorder},
};

const INK: Color32 = Color32::from_rgb(232, 235, 234);
const MUTED: Color32 = Color32::from_rgb(157, 167, 170);
const ACCENT: Color32 = Color32::from_rgb(92, 193, 172);
const PANEL: Color32 = Color32::from_rgb(22, 25, 27);
const VIDEO: Color32 = Color32::from_rgb(11, 13, 14);
const SURFACE: Color32 = Color32::from_rgb(32, 36, 38);
const LINE: Color32 = Color32::from_rgb(47, 54, 55);
const ARCHIVE: Color32 = Color32::from_rgb(87, 168, 148);
const LOCAL_CLIP: Color32 = Color32::from_rgb(116, 156, 219);

pub fn run(imports: Vec<String>) -> Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1280.0, 800.0])
            .with_min_inner_size([800.0, 550.0]),
        ..Default::default()
    };
    eframe::run_native(
        "Lumen NVR",
        options,
        Box::new(move |creation| {
            let mut style = (*creation.egui_ctx.style()).clone();
            style.visuals = egui::Visuals::dark();
            style.visuals.panel_fill = PANEL;
            style.visuals.window_fill = PANEL;
            style.visuals.override_text_color = Some(INK);
            style.visuals.faint_bg_color = SURFACE;
            style.visuals.extreme_bg_color = VIDEO;
            style.visuals.widgets.inactive.bg_fill = SURFACE;
            style.visuals.widgets.inactive.weak_bg_fill = SURFACE;
            style.visuals.widgets.hovered.bg_fill = LINE;
            style.visuals.widgets.hovered.weak_bg_fill = LINE;
            style.visuals.selection.bg_fill = Color32::from_rgb(31, 72, 63);
            style.visuals.widgets.active.fg_stroke.color = ACCENT;
            style.spacing.item_spacing = egui::vec2(8.0, 7.0);
            style.spacing.button_padding = egui::vec2(9.0, 5.0);
            style.spacing.interact_size.y = 26.0;
            creation.egui_ctx.set_style(style);
            Ok(Box::new(Viewer::new(imports, creation.egui_ctx.clone())))
        }),
    )
    .map_err(|error| anyhow::anyhow!("Could not launch the desktop viewer: {error}"))
}

enum Work {
    Scan(Result<Vec<Discovery>>),
    Device(Result<(Device, String)>),
    ConnectionTest(Result<Device>),
    Archive(u64, usize, NaiveDate, Result<Vec<devices::ArchiveRange>>),
}

struct Input {
    setup: Setup,
    scanning: bool,
    saving: bool,
    found: Vec<Discovery>,
    notice: String,
    show: bool,
}

struct Tile {
    player: Player,
    texture: Option<egui::TextureHandle>,
    frame: Option<Frame>,
    archive: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum View {
    Live,
    Playback,
}

struct Viewer {
    context: egui::Context,
    settings: Settings,
    passwords: HashMap<Uuid, String>,
    tiles: HashMap<usize, Tile>,
    failures: HashMap<usize, String>,
    disabled: HashSet<usize>,
    live_quality: HashMap<usize, StreamQuality>,
    recordings: HashMap<usize, Recorder>,
    finishing: HashSet<usize>,
    input: Input,
    work: Sender<Work>,
    results: Receiver<Work>,
    selected: usize,
    focus_started: Option<Instant>,
    last_focus_click: Option<f64>,
    grid_touch: Option<(egui::TouchId, egui::Pos2)>,
    grid_scroll_x: f32,
    fit_video: bool,
    pending_camera: Option<usize>,
    view: View,
    date: String,
    date_entry: String,
    seconds: u32,
    playback_origin: Option<(u32, u64)>,
    archive_request: u64,
    timeline_span: u32,
    timeline_start: u32,
    pending_speed: Option<(f64, Instant)>,
    archive_day: Option<(usize, NaiveDate)>,
    archive_loading: bool,
    archive_ranges: Vec<devices::ArchiveRange>,
    unmuted: Option<usize>,
    status: String,
    transient: bool,
}

impl Viewer {
    fn new(imports: Vec<String>, context: egui::Context) -> Self {
        let (work, results) = mpsc::channel();
        let (mut settings, status) = match Settings::load() {
            Ok(settings) => (settings, String::new()),
            Err(error) => (
                Settings::default(),
                format!("Could not read saved setup. {error}"),
            ),
        };
        let transient = !imports.is_empty();
        let mut passwords = HashMap::new();
        if transient {
            let devices = imports
                .iter()
                .enumerate()
                .filter_map(|(index, source)| {
                    let mut url = Url::parse(source).ok()?;
                    let id = Uuid::new_v4();
                    let user = url.username().to_string();
                    passwords.insert(id, url.password().unwrap_or_default().into());
                    url.set_password(None).ok()?;
                    url.set_username("").ok()?;
                    let name = format!("Camera {}", index + 1);
                    Some(Device {
                        id,
                        name: name.clone(),
                        address: url.to_string(),
                        serial: String::new(),
                        username: user,
                        mode: Mode::Rtsp,
                        cameras: vec![Camera {
                            name,
                            uri: url.into(),
                            channel: 1,
                        }],
                    })
                })
                .collect::<Vec<_>>();
            settings = Settings {
                slots: (0..devices.len()).map(Some).collect(),
                devices,
                layout: 4,
                ..Default::default()
            };
        }
        if ![2, 4, 6, 8, 16].contains(&settings.layout) {
            settings.layout = 4;
        }
        let mut viewer = Self {
            input: Input {
                show: settings.devices.is_empty(),
                scanning: false,
                saving: false,
                found: Vec::new(),
                notice: String::new(),
                setup: Setup {
                    mode: Mode::Dahua,
                    address: String::new(),
                    endpoint: String::new(),
                    name: String::new(),
                    serial: String::new(),
                    username: String::new(),
                    password: String::new(),
                    channels: 0,
                    substream: true,
                },
            },
            settings,
            context,
            passwords,
            tiles: HashMap::new(),
            failures: HashMap::new(),
            disabled: HashSet::new(),
            live_quality: HashMap::new(),
            recordings: HashMap::new(),
            finishing: HashSet::new(),
            work,
            results,
            selected: 0,
            focus_started: None,
            last_focus_click: None,
            grid_touch: None,
            grid_scroll_x: 0.0,
            fit_video: false,
            pending_camera: None,
            view: View::Live,
            date: Local::now().date_naive().to_string(),
            seconds: 0,
            date_entry: String::new(),
            playback_origin: None,
            archive_request: 0,
            timeline_span: 86_400,
            timeline_start: 0,
            pending_speed: None,
            archive_day: None,
            archive_loading: false,
            archive_ranges: Vec::new(),
            unmuted: None,
            status,
            transient,
        };
        if viewer.input.show {
            viewer.scan();
        }
        viewer
    }

    fn scan(&mut self) {
        if self.input.scanning {
            return;
        }
        self.input.scanning = true;
        self.input.notice.clear();
        let sender = self.work.clone();
        std::thread::spawn(move || {
            let _ = sender.send(Work::Scan(devices::discover()));
        });
    }

    fn connect(&mut self, save: bool) {
        if self.input.saving {
            return;
        }
        self.input.saving = true;
        self.input.notice.clear();
        let input = &mut self.input.setup;
        let task = Setup {
            mode: input.mode,
            address: input.address.clone(),
            endpoint: input.endpoint.clone(),
            name: input.name.clone(),
            serial: input.serial.clone(),
            username: input.username.clone(),
            password: input.password.clone(),
            channels: input.channels,
            substream: input.substream,
        };
        let sender = self.work.clone();
        std::thread::spawn(move || {
            let result = devices::prepare(&task);
            let update = if save {
                Work::Device(result.and_then(|device| {
                    device.set_password(&task.password)?;
                    Ok((device, task.password))
                }))
            } else {
                Work::ConnectionTest(result)
            };
            let _ = sender.send(update);
        });
    }

    fn persist(&mut self) {
        if !self.transient
            && let Err(error) = self.settings.save()
        {
            self.status = format!("Could not save the workspace. {error}");
        }
    }

    fn process_workers(&mut self) {
        while let Ok(update) = self.results.try_recv() {
            match update {
                Work::Scan(result) => {
                    self.input.scanning = false;
                    match result {
                        Ok(found) => {
                            if found.is_empty() {
                                self.input.notice = "No ONVIF replies. You can enter the recorder address manually.".into();
                            }
                            self.input.found = found;
                        }
                        Err(error) => self.input.notice = error.to_string(),
                    }
                }
                Work::ConnectionTest(result) => {
                    self.input.saving = false;
                    self.input.notice = match result {
                        Ok(device) => {
                            self.input.setup.serial.clone_from(&device.serial);
                            format!("Connected · {} channels", device.cameras.len())
                        }
                        Err(error) => error.to_string(),
                    };
                }
                Work::Device(result) => {
                    self.input.saving = false;
                    match result {
                        Ok((device, password)) => {
                            let start = self.camera_count();
                            let end = start + device.cameras.len();
                            self.passwords.insert(device.id, password);
                            self.status = if device.serial.is_empty() {
                                format!("{} added", device.name)
                            } else {
                                format!("{} added · SN {}", device.name, device.serial)
                            };
                            self.settings.devices.push(device);
                            self.input.setup.password.clear();
                            for camera in start..end {
                                if let Some(empty) =
                                    self.settings.slots.iter_mut().find(|slot| slot.is_none())
                                {
                                    *empty = Some(camera);
                                } else {
                                    self.settings.slots.push(Some(camera));
                                }
                            }
                            self.input.show = false;
                            self.persist();
                        }
                        Err(error) => self.input.notice = error.to_string(),
                    }
                }
                Work::Archive(request, index, date, result) => {
                    if request != self.archive_request || self.archive_day != Some((index, date)) {
                        continue;
                    }
                    self.archive_loading = false;
                    match result {
                        Ok(ranges) => {
                            self.archive_ranges = ranges;
                            self.autoplay_day(index, date);
                        }
                        Err(error) => {
                            self.archive_day = None;
                            let local = self.local_archive_ranges(index);
                            if let Some(second) =
                                archive_start(date, self.seconds, local.into_iter())
                            {
                                self.seconds = second;
                                if let Err(error) = self.playback() {
                                    self.status = error.to_string();
                                }
                            } else {
                                self.status =
                                    format!("Could not load the recorder timeline. {error}");
                            }
                        }
                    }
                }
            }
        }
    }

    fn camera_count(&self) -> usize {
        self.settings
            .devices
            .iter()
            .map(|device| device.cameras.len())
            .sum()
    }

    fn camera(&self, index: usize) -> Option<(&Device, &Camera)> {
        let mut remaining = index;
        for device in &self.settings.devices {
            if let Some(camera) = device.cameras.get(remaining) {
                return Some((device, camera));
            }
            remaining -= device.cameras.len();
        }
        None
    }

    fn slot(&self, index: usize) -> Option<usize> {
        self.settings.slots.get(index).copied().flatten()
    }

    fn assign(&mut self, slot: usize, camera: usize) {
        self.settings
            .slots
            .resize(self.settings.slots.len().max(slot + 1), None);
        if let Some(previous) = self
            .settings
            .slots
            .iter()
            .position(|value| *value == Some(camera))
        {
            self.settings.slots.swap(slot, previous);
        } else {
            self.settings.slots[slot] = Some(camera);
        }
        self.select(slot);
        self.persist();
    }

    fn select(&mut self, slot: usize) {
        if self.selected != slot && self.view == View::Playback {
            let position = self.playback_second();
            self.go_live();
            self.selected = slot;
            if let Some(index) = self.slot(slot) {
                self.view = View::Playback;
                self.seconds = position;
                self.open_archive_day(index);
            }
        }
        self.selected = slot;
    }

    fn go_live(&mut self) {
        if self.view == View::Playback {
            self.status.clear();
        }
        if self.view == View::Playback
            && let Some(index) = self.slot(self.selected)
        {
            if self
                .recordings
                .get(&index)
                .is_some_and(Recorder::is_playback_capture)
                && let Err(error) = self.toggle_record(index)
            {
                self.status = error.to_string();
            }
            if let Some(tile) = self.tiles.remove(&index) {
                tile.player.stop_async();
            }
        }
        if self.view == View::Playback {
            self.archive_request += 1;
            self.archive_loading = false;
            self.archive_day = None;
            self.archive_ranges.clear();
            self.playback_origin = None;
        }
        self.view = View::Live;
        self.pending_speed = None;
    }

    fn device_camera(&mut self, index: usize) -> Result<(Device, Camera, String)> {
        let (device, camera) = self.camera(index).context("Choose a camera first")?;
        let (device, camera) = (device.clone(), camera.clone());
        let password = match self.passwords.get(&device.id) {
            Some(password) => password.clone(),
            None => {
                let password = device
                    .password()
                    .context("Could not read the saved password")?;
                self.passwords.insert(device.id, password.clone());
                password
            }
        };
        Ok((device, camera, password))
    }

    fn ensure_live(&mut self, index: usize) {
        if self.tiles.contains_key(&index)
            || self.failures.contains_key(&index)
            || self.disabled.contains(&index)
            || self.view == View::Playback && self.slot(self.selected) == Some(index)
        {
            return;
        }
        let result = self
            .device_camera(index)
            .and_then(|(device, camera, password)| {
                Player::open_with_audio(
                    device.live_stream(
                        &camera,
                        &password,
                        self.live_quality.get(&index).copied(),
                    )?,
                    self.unmuted == Some(index),
                )
            });
        match result {
            Ok(player) => {
                player.set_preview(
                    self.focus_started.is_some() && self.slot(self.selected) == Some(index),
                    self.settings.layout,
                );
                self.tiles.insert(
                    index,
                    Tile {
                        player,
                        texture: None,
                        frame: None,
                        archive: false,
                    },
                );
            }
            Err(error) => {
                self.failures.insert(index, error.to_string());
            }
        }
    }

    fn update_tile(&mut self, context: &egui::Context, index: usize) {
        let Some(tile) = self.tiles.get_mut(&index) else {
            return;
        };
        if let Some(error) = tile.player.poll() {
            if tile.archive {
                self.status = if error == "End of stream" {
                    "Playback ended. Select another time on the timeline.".into()
                } else {
                    format!("Playback failed. {error}")
                };
            }
            self.failures.insert(index, error.into());
            if let Some(tile) = self.tiles.remove(&index) {
                tile.player.stop_async();
            }
            return;
        }
        if let Some(frame) = tile.player.take_frame() {
            if tile.archive && tile.frame.is_none() {
                self.status = format!("Playing {} at {}", self.date, clock(self.seconds));
            }
            if tile.archive
                && let Some(recorder) = self.recordings.get_mut(&index)
                && let Err(error) = recorder.push_frame(&frame)
            {
                self.status = error.to_string();
            }
            let image =
                egui::ColorImage::from_rgba_premultiplied([frame.width, frame.height], &frame.rgba);
            if let Some(texture) = &mut tile.texture {
                texture.set(image, egui::TextureOptions::LINEAR);
            } else {
                tile.texture = Some(context.load_texture(
                    format!("feed-{index}"),
                    image,
                    egui::TextureOptions::LINEAR,
                ));
            }
            if let Some(previous) = tile.frame.replace(frame) {
                tile.player.recycle_frame(previous);
            }
        }
    }

    fn poll_recordings(&mut self) {
        let done = self
            .recordings
            .iter()
            .filter_map(|(index, recorder)| recorder.poll().map(|result| (*index, result)))
            .collect::<Vec<_>>();
        for (index, result) in done {
            self.recordings.remove(&index);
            self.finishing.remove(&index);
            if let Some(tile) = self.tiles.get(&index) {
                tile.player.detach_playback_audio();
            }
            match result {
                Ok(clip) => {
                    self.status = format!("Saved {}", clip.path.display());
                    self.settings.clips.push(clip);
                    self.persist();
                }
                Err(error) => self.status = error.to_string(),
            }
        }
    }

    fn toggle_record(&mut self, index: usize) -> Result<()> {
        if let Some(recorder) = self.recordings.get_mut(&index) {
            recorder.stop()?;
            if let Some(tile) = self.tiles.get(&index) {
                tile.player.detach_playback_audio();
            }
            self.finishing.insert(index);
            return Ok(());
        }
        let (device, camera, password) = self.device_camera(index)?;
        let dir = Settings::directory()?.join("recordings");
        let include_audio = self.unmuted == Some(index);
        let recorder = if self.view == View::Playback {
            let tile = self
                .tiles
                .get(&index)
                .filter(|tile| tile.archive)
                .context("Play a recording before starting playback capture")?;
            let frame = tile
                .frame
                .as_ref()
                .context("Wait for playback to load before recording")?;
            let recorder =
                Recorder::capture_playback(frame, &dir, device.id, camera.channel, include_audio)?;
            recorder.attach_playback_audio(&tile.player);
            recorder
        } else {
            Recorder::start(
                device.live_stream(&camera, &password, self.live_quality.get(&index).copied())?,
                &dir,
                device.id,
                camera.channel,
                include_audio,
            )?
        };
        self.recordings.insert(index, recorder);
        self.status = format!("Recording {}", camera.name);
        Ok(())
    }

    fn playback(&mut self) -> Result<()> {
        let index = self.slot(self.selected).context("Choose a camera")?;
        let (device, camera, password) = self.device_camera(index)?;
        let date = NaiveDate::parse_from_str(&self.date, "%Y-%m-%d")
            .context("Enter the date as YYYY-MM-DD")?;
        let point = date
            .and_hms_opt(
                self.seconds / 3600,
                self.seconds % 3600 / 60,
                self.seconds % 60,
            )
            .context("Invalid timeline position")?;
        let timestamp = Local
            .from_local_datetime(&point)
            .earliest()
            .context("This local time does not exist")?
            .with_timezone(&Utc);
        let clip = self.settings.clips.iter().find(|clip| {
            clip.device == device.id
                && clip.channel == camera.channel
                && clip.start <= timestamp
                && timestamp < clip.end
                && clip.path.is_file()
        });
        let mut offset = 0;
        let mut player = if let Some(clip) = clip {
            let path = std::fs::canonicalize(&clip.path)?;
            let uri = Url::from_file_path(&path)
                .map_err(|_| anyhow::anyhow!("Could not open the recording path"))?;
            let mut player = Player::open_with_audio(uri, self.unmuted == Some(index))?;
            offset = (timestamp - clip.start).num_milliseconds().max(0) as u64;
            player.start_at = (offset != 0).then_some(offset);
            player
        } else {
            anyhow::ensure!(
                device.mode != Mode::Dahua
                    || self.archive_day != Some((index, date))
                    || self.archive_loading
                    || self
                        .archive_ranges
                        .iter()
                        .any(|range| range.start <= point && point < range.end),
                "No recording covers {}. Choose a colored range on the timeline.",
                clock(self.seconds)
            );
            Player::open_with_audio(
                device.replay(&camera, point, &password)?,
                self.unmuted == Some(index),
            )?
        };
        player.paused = false;
        if let Some(recorder) = self.recordings.get(&index)
            && !self.finishing.contains(&index)
        {
            recorder.attach_playback_audio(&player);
        }
        player.set_preview(self.focus_started.is_some(), self.settings.layout);
        self.failures.remove(&index);
        if let Some(previous) = self.tiles.insert(
            index,
            Tile {
                player,
                texture: None,
                frame: None,
                archive: true,
            },
        ) {
            previous.player.stop_async();
        }
        self.view = View::Playback;
        self.playback_origin = Some((self.seconds, offset));
        self.pending_speed = None;
        self.status = format!(
            "Opening {} at {} {}…",
            camera.name,
            self.date,
            clock(self.seconds)
        );
        Ok(())
    }

    fn enter_playback(&mut self) {
        let Some(index) = self.slot(self.selected) else {
            return;
        };
        if self.view == View::Playback {
            return;
        }
        let now = Local::now();
        self.date = now.format("%Y-%m-%d").to_string();
        self.seconds = now.num_seconds_from_midnight();
        self.view = View::Playback;
        self.open_archive_day(index);
    }

    fn playback_second(&self) -> u32 {
        let Some((origin, offset)) = self.playback_origin else {
            return self.seconds;
        };
        let Some(tile) = self
            .slot(self.selected)
            .and_then(|index| self.tiles.get(&index))
        else {
            return self.seconds;
        };
        (u64::from(origin) + tile.player.position().saturating_sub(offset) / 1000).min(86_399)
            as u32
    }

    fn local_archive_ranges(&self, index: usize) -> Vec<devices::ArchiveRange> {
        let Some((device, camera)) = self.camera(index) else {
            return Vec::new();
        };
        self.settings
            .clips
            .iter()
            .filter(|clip| {
                clip.device == device.id && clip.channel == camera.channel && clip.path.is_file()
            })
            .map(|clip| devices::ArchiveRange {
                start: clip.start.with_timezone(&Local).naive_local(),
                end: clip.end.with_timezone(&Local).naive_local(),
            })
            .collect()
    }

    fn autoplay_day(&mut self, index: usize, date: NaiveDate) {
        let ranges = self
            .archive_ranges
            .iter()
            .copied()
            .chain(self.local_archive_ranges(index));
        if let Some(second) = archive_start(date, self.seconds, ranges) {
            self.seconds = second;
            self.timeline_start = second / self.timeline_span * self.timeline_span;
            if let Err(error) = self.playback() {
                self.status = error.to_string();
            }
        } else {
            self.status = "No recordings for this camera on this date.".into();
        }
    }

    fn open_archive_day(&mut self, index: usize) {
        let Ok(date) = NaiveDate::parse_from_str(&self.date, "%Y-%m-%d") else {
            self.status = "Enter the date as YYYY-MM-DD.".into();
            return;
        };
        self.archive_request += 1;
        let request = self.archive_request;
        self.archive_day = Some((index, date));
        self.archive_loading = false;
        self.archive_ranges.clear();
        self.playback_origin = None;
        self.pending_speed = None;
        self.failures.remove(&index);
        if let Some(tile) = self.tiles.remove(&index) {
            tile.player.stop_async();
        }
        if !self
            .camera(index)
            .is_some_and(|(device, _)| device.mode == Mode::Dahua)
        {
            self.autoplay_day(index, date);
            return;
        }
        let (device, camera, password) = match self.device_camera(index) {
            Ok(device) => device,
            Err(error) => {
                self.status = error.to_string();
                return;
            }
        };
        self.archive_loading = true;
        self.status = "Loading recorder timeline…".into();
        let sender = self.work.clone();
        let context = self.context.clone();
        std::thread::spawn(move || {
            let _ = sender.send(Work::Archive(
                request,
                index,
                date,
                devices::dahua_archive_day(&device, camera.channel, date, &password),
            ));
            context.request_repaint();
        });
    }

    fn back_to_grid(&mut self) {
        self.go_live();
        self.focus_started = None;
    }

    fn open_devices(&mut self) {
        self.back_to_grid();
        self.input.show = true;
        self.scan();
        for (_, tile) in self.tiles.drain() {
            tile.player.stop_async();
        }
    }

    fn workspace_toolbar(&mut self, context: &egui::Context, grid: bool) {
        egui::TopBottomPanel::top("workspace-toolbar")
            .frame(
                egui::Frame::NONE
                    .fill(PANEL)
                    .inner_margin(egui::Margin::symmetric(14, 8)),
            )
            .show(context, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if grid {
                        ui.label(RichText::new("Live grid").strong());
                        ui.separator();
                        for count in [2, 4, 6, 8, 16] {
                            if ui
                                .selectable_label(self.settings.layout == count, count.to_string())
                                .clicked()
                                && self.settings.layout != count
                            {
                                self.settings.layout = count;
                                for tile in self.tiles.values() {
                                    tile.player.set_preview(false, count);
                                }
                                self.persist();
                            }
                        }
                        let page = self.page();
                        let pages = self.page_count();
                        ui.separator();
                        if ui
                            .add_enabled(page > 0, egui::Button::new("‹"))
                            .on_hover_text("Previous page")
                            .clicked()
                        {
                            self.turn_page(-1);
                        }
                        ui.label(
                            RichText::new(format!("{} / {pages}", page + 1))
                                .monospace()
                                .color(MUTED),
                        );
                        if ui
                            .add_enabled(page + 1 < pages, egui::Button::new("›"))
                            .on_hover_text("Next page")
                            .clicked()
                        {
                            self.turn_page(1);
                        }
                        if self.slot(self.selected).is_some() && ui.button("Open camera").clicked()
                        {
                            self.focus_started = Some(Instant::now());
                        }
                        if let Some(index) = self
                            .pending_camera
                            .filter(|index| self.slot(self.selected) != Some(*index))
                            && ui.button("Assign to tile").clicked()
                        {
                            self.assign(self.selected, index);
                        }
                    } else {
                        if ui.button("‹ Back to grid").on_hover_text("Esc").clicked() {
                            self.back_to_grid();
                        }
                        ui.separator();
                        if let Some((device, camera)) = self
                            .slot(self.selected)
                            .and_then(|index| self.camera(index))
                        {
                            ui.label(RichText::new(&camera.name).size(16.0).strong());
                            ui.label(
                                RichText::new(format!(
                                    "{}  /  Ch {:02}",
                                    device.name, camera.channel
                                ))
                                .color(MUTED),
                            );
                        }
                    }
                    ui.separator();
                    ui.selectable_value(&mut self.fit_video, true, "Fit");
                    ui.selectable_value(&mut self.fit_video, false, "Fill");
                    if self.focus_started.is_some() && self.view == View::Live {
                        self.live_quality_menu(ui);
                    }
                });
            });
    }

    fn live_quality_menu(&mut self, ui: &mut egui::Ui) {
        let Some(index) = self.slot(self.selected) else {
            return;
        };
        let Some(default) = self
            .camera(index)
            .and_then(|(device, camera)| device.live_quality(camera))
        else {
            return;
        };
        let current = self.live_quality.get(&index).copied().unwrap_or(default);
        let mut selected = current;
        let description = self
            .tiles
            .get(&index)
            .and_then(|tile| tile.player.source_resolution())
            .map_or_else(
                || current.label().to_owned(),
                |(width, height)| format!("{} · {width}×{height}", current.label()),
            );
        egui::ComboBox::from_id_salt("live-quality")
            .selected_text(description)
            .width(52.0)
            .show_ui(ui, |ui| {
                ui.selectable_value(&mut selected, StreamQuality::Sd, "SD · Substream");
                ui.selectable_value(&mut selected, StreamQuality::Hd, "HD · Main stream");
            });
        if selected != current {
            self.live_quality.insert(index, selected);
            self.failures.remove(&index);
            if let Some(tile) = self.tiles.remove(&index) {
                tile.player.stop_async();
            }
        }
    }

    fn grid_footer(&self, context: &egui::Context) {
        egui::TopBottomPanel::bottom("grid-status")
            .frame(
                egui::Frame::NONE
                    .fill(PANEL)
                    .inner_margin(egui::Margin::symmetric(14, 5)),
            )
            .show(context, |ui| {
                let start = self.page() * self.settings.layout;
                let on_page =
                    (start..start + self.settings.layout).filter_map(|slot| self.slot(slot));
                let ready = on_page
                    .clone()
                    .filter(|index| {
                        self.tiles
                            .get(index)
                            .is_some_and(|tile| tile.frame.is_some())
                    })
                    .count();
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(format!(
                            "●  {ready} / {} cameras streaming",
                            on_page.count()
                        ))
                        .small()
                        .color(ACCENT),
                    );
                    if !self.recordings.is_empty() {
                        ui.label(
                            RichText::new(format!("●  {} recording", self.recordings.len()))
                                .small()
                                .color(Color32::LIGHT_RED),
                        );
                    }
                    if !self.status.is_empty() {
                        ui.label(RichText::new(&self.status).small().color(MUTED));
                    }
                });
            });
    }

    fn sources(&mut self, context: &egui::Context) {
        egui::SidePanel::left("sources")
            .resizable(true)
            .default_width(205.0)
            .frame(egui::Frame::NONE.fill(PANEL).inner_margin(10))
            .width_range(190.0..=320.0)
            .show(context, |ui| {
                ui.add_space(5.0);
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Cameras").strong().size(16.0));
                });
                ui.separator();
                if self.settings.devices.is_empty() {
                    ui.label(
                        RichText::new("Add a recorder or RTSP camera to start watching.")
                            .color(MUTED),
                    );
                }
                let mut clicked = None;
                egui::ScrollArea::vertical().show(ui, |ui| {
                    let mut index = 0;
                    for device in &self.settings.devices {
                        ui.add_space(6.0);
                        ui.label(RichText::new(&device.name).strong());
                        ui.label(
                            RichText::new(if device.serial.is_empty() {
                                device.mode.label().into()
                            } else {
                                format!("SN {}", device.serial)
                            })
                            .small()
                            .color(MUTED),
                        );
                        for camera in &device.cameras {
                            let response = ui.add_sized(
                                [ui.available_width(), 30.0],
                                egui::Button::new(format!(
                                    "{:02}    {}",
                                    camera.channel, camera.name
                                ))
                                .selected(self.slot(self.selected) == Some(index))
                                .sense(Sense::click_and_drag()),
                            );
                            response.dnd_set_drag_payload(index);
                            if response.clicked() {
                                clicked = Some(index);
                            }
                            index += 1;
                        }
                    }
                });
                if let Some(index) = clicked {
                    self.pending_camera = Some(index);
                    if let Some(slot) = self
                        .settings
                        .slots
                        .iter()
                        .position(|slot| *slot == Some(index))
                    {
                        self.select(slot);
                    }
                }
            });
    }

    fn devices_workspace(&mut self, context: &egui::Context) {
        egui::CentralPanel::default()
            .frame(egui::Frame::NONE.fill(VIDEO).inner_margin(22))
            .show(context, |ui| {
                ui.label(RichText::new("Devices").size(27.0).strong());
                ui.add_space(9.0);
                ui.columns(2, |columns| {
                    egui::Frame::NONE
                        .fill(PANEL)
                        .corner_radius(6)
                        .inner_margin(16)
                        .show(&mut columns[0], |ui| {
                            ui.set_min_width(ui.available_width());
                            self.device_directory(ui);
                        });
                    egui::Frame::NONE
                        .fill(PANEL)
                        .corner_radius(6)
                        .inner_margin(16)
                        .show(&mut columns[1], |ui| {
                            ui.set_min_width(ui.available_width());
                            self.device_form(ui);
                        });
                });
            });
    }

    fn device_directory(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            ui.label(RichText::new("On this network").size(17.0).strong());
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui
                    .add_enabled(!self.input.scanning, egui::Button::new("Rescan"))
                    .clicked()
                {
                    self.scan();
                }
                if self.input.scanning {
                    ui.spinner();
                }
            });
        });
        ui.separator();
        egui::ScrollArea::vertical()
            .id_salt("device-directory")
            .show(ui, |ui| {
                for device in &self.settings.devices {
                    ui.label(RichText::new(&device.name).strong());
                    ui.label(
                        RichText::new(format!(
                            "{}  /  {} channels",
                            device.address,
                            device.cameras.len()
                        ))
                        .small()
                        .color(MUTED),
                    );
                    if !device.serial.is_empty() {
                        ui.label(
                            RichText::new(format!("SN {}", device.serial))
                                .monospace()
                                .small()
                                .color(MUTED),
                        );
                    }
                    ui.separator();
                }
                if self.input.found.is_empty() {
                    ui.label(
                        RichText::new(if self.input.scanning {
                            "Looking for devices…"
                        } else {
                            "Enter an address to add a device manually."
                        })
                        .color(MUTED),
                    );
                }
                for device in &self.input.found {
                    if self
                        .settings
                        .devices
                        .iter()
                        .any(|saved| saved.address == device.address)
                    {
                        continue;
                    }
                    let label = format!("{}    {}", device.name, device.address);
                    if ui
                        .add_sized(
                            [ui.available_width(), 38.0],
                            egui::Button::new(label)
                                .selected(self.input.setup.address == device.address),
                        )
                        .clicked()
                    {
                        self.input.setup.address.clone_from(&device.address);
                        self.input.setup.name.clone_from(&device.name);
                        self.input.setup.endpoint.clone_from(&device.endpoint);
                        self.input.setup.serial.clear();
                        self.input.setup.mode = if device.name.to_lowercase().contains("dahua") {
                            Mode::Dahua
                        } else {
                            Mode::Onvif
                        };
                        self.input.notice.clear();
                    }
                }
            });
    }

    fn device_form(&mut self, ui: &mut egui::Ui) {
        if self.input.saving {
            ui.disable();
        }
        ui.label(RichText::new("Add a device").size(19.0).strong());
        ui.add_space(5.0);
        let input = &mut self.input.setup;
        ui.horizontal_wrapped(|ui| {
            for mode in [Mode::Dahua, Mode::Onvif, Mode::Rtsp] {
                if ui
                    .selectable_value(&mut input.mode, mode, mode.label())
                    .changed()
                {
                    input.serial.clear();
                    self.input.notice.clear();
                }
            }
            ui.add_enabled(false, egui::Button::new("P2P"))
                .on_disabled_hover_text("P2P requires a supported vendor connection.");
        });
        ui.separator();
        let field_width = (ui.available_width() - 118.0).max(115.0);
        egui::Grid::new("device-fields")
            .num_columns(2)
            .spacing([13.0, 10.0])
            .show(ui, |ui| {
                ui.label("Name");
                ui.add(egui::TextEdit::singleline(&mut input.name).desired_width(field_width));
                ui.end_row();
                ui.label(if input.mode == Mode::Rtsp {
                    "RTSP URL"
                } else {
                    "IP / hostname"
                });
                if ui
                    .add(egui::TextEdit::singleline(&mut input.address).desired_width(field_width))
                    .changed()
                {
                    input.endpoint.clear();
                    input.serial.clear();
                    self.input.notice.clear();
                }
                ui.end_row();
                if input.mode != Mode::Rtsp {
                    ui.label("Serial number");
                    ui.label(
                        RichText::new(if input.serial.is_empty() {
                            "Read on connection"
                        } else {
                            &input.serial
                        })
                        .small()
                        .color(MUTED),
                    );
                    ui.end_row();
                }
                ui.label("Username");
                ui.add(egui::TextEdit::singleline(&mut input.username).desired_width(field_width));
                ui.end_row();
                ui.label("Password");
                ui.add(
                    egui::TextEdit::singleline(&mut input.password)
                        .password(true)
                        .desired_width(field_width),
                );
                ui.end_row();
                if input.mode == Mode::Dahua {
                    ui.label("Channels");
                    ui.horizontal_wrapped(|ui| {
                        ui.add(egui::DragValue::new(&mut input.channels).range(0..=32));
                        if input.channels == 0 {
                            ui.label("Auto");
                        }
                        ui.checkbox(&mut input.substream, "Use substreams");
                    });
                    ui.end_row();
                }
            });
        ui.add_space(5.0);
        ui.label(
            RichText::new("Passwords are saved in the system credential store.")
                .small()
                .color(MUTED),
        );
        if !self.input.notice.is_empty() {
            ui.label(RichText::new(&self.input.notice).color(MUTED));
        }
        let enabled = !self.input.saving && !self.input.setup.address.trim().is_empty();
        let can_test = self.input.setup.mode != Mode::Rtsp;
        ui.horizontal_wrapped(|ui| {
            if can_test
                && ui
                    .add_enabled(enabled, egui::Button::new("Test connection"))
                    .clicked()
            {
                self.connect(false);
            }
            if ui
                .add_enabled(
                    enabled,
                    egui::Button::new(RichText::new("Add device").strong()).fill(SURFACE),
                )
                .clicked()
            {
                self.connect(true);
            }
            if self.input.saving {
                ui.spinner();
            }
        });
    }

    fn toggle_focus(&mut self, slot: usize, click_time: f64) {
        if self.last_focus_click == Some(click_time) || self.slot(slot).is_none() {
            return;
        }
        self.last_focus_click = Some(click_time);
        if self.view == View::Playback {
            self.back_to_grid();
            self.context.request_repaint();
            return;
        }
        if self.focus_started.take().is_none() {
            self.select(slot);
            self.focus_started = Some(Instant::now());
        }
        self.context.request_repaint();
    }

    fn paint_tile(
        &mut self,
        ui: &mut egui::Ui,
        slot: usize,
        dimensions: Vec2,
        visible: &mut HashSet<usize>,
    ) {
        let camera = self.slot(slot);
        if let Some(index) = camera {
            visible.insert(index);
            self.ensure_live(index);
            self.update_tile(ui.ctx(), index);
        }
        let (area, response) = ui.allocate_exact_size(dimensions, Sense::click_and_drag());
        ui.painter().rect_filled(area, 0, VIDEO);
        if let Some(texture) = camera
            .and_then(|index| self.tiles.get(&index))
            .and_then(|tile| tile.texture.as_ref())
        {
            let (image, uv) = video_rect(area, texture.size_vec2(), self.fit_video);
            ui.painter().image(texture.id(), image, uv, Color32::WHITE);
        } else {
            let message = camera.map_or("Drop a camera here", |index| {
                if self.archive_loading && self.view == View::Playback {
                    "Loading recordings…"
                } else if self.disabled.contains(&index) && self.view == View::Live {
                    "Live stopped"
                } else if self.failures.contains_key(&index) {
                    "Stream unavailable"
                } else if self.tiles.contains_key(&index) {
                    "Connecting…"
                } else {
                    "No playback stream"
                }
            });
            ui.painter().text(
                area.center(),
                egui::Align2::CENTER_CENTER,
                message,
                egui::FontId::proportional(13.0),
                MUTED,
            );
        }
        if let Some(index) = camera {
            let label = self.camera(index).map_or_else(
                || "Camera".into(),
                |(_, camera)| format!("Ch {:02}", camera.channel),
            );
            let recording =
                self.recordings.contains_key(&index) && !self.finishing.contains(&index);
            let painter = ui.painter().with_clip_rect(area);
            let font = egui::FontId::proportional(13.0);
            let galley = painter.layout_no_wrap(label, font.clone(), Color32::WHITE);
            let rec = recording.then(|| painter.layout_no_wrap("Rec".into(), font, Color32::WHITE));
            let width = galley.size().x + rec.as_ref().map_or(0.0, |rec| 21.0 + rec.size().x);
            let position = egui::pos2(
                area.right() - width - 12.0,
                area.bottom() - galley.size().y - 8.0,
            );
            let backdrop = egui::Rect::from_min_size(
                position - egui::vec2(5.0, 2.0),
                egui::vec2(width + 10.0, galley.size().y + 4.0),
            );
            painter.rect_filled(backdrop, 3, Color32::from_black_alpha(170));
            if let Some(rec) = rec {
                let badge_x = position.x + galley.size().x;
                painter.galley(egui::pos2(badge_x + 21.0, position.y), rec, Color32::WHITE);
                let phase = ui.input(|input| input.time).rem_euclid(1.0);
                let (color, next) = if phase < 0.5 {
                    (Color32::from_rgb(255, 68, 72), 0.5 - phase)
                } else {
                    (Color32::from_rgb(101, 34, 37), 1.0 - phase)
                };
                painter.circle_filled(egui::pos2(badge_x + 12.0, backdrop.center().y), 3.5, color);
                ui.ctx()
                    .request_repaint_after(Duration::from_secs_f64(next));
            }
            painter.galley(position, galley, Color32::WHITE);
            if self.grid_touch.is_none() {
                response.dnd_set_drag_payload(index);
            }
        }
        if self.focus_started.is_none() && slot == self.selected {
            ui.painter().rect_stroke(
                area,
                0,
                Stroke::new(1.0_f32, ACCENT),
                egui::StrokeKind::Inside,
            );
        }
        if response.double_clicked() && camera.is_some() {
            self.toggle_focus(slot, ui.input(|input| input.time));
        } else if let Some(index) = response.dnd_release_payload::<usize>() {
            self.assign(slot, *index);
        } else if response.clicked() {
            if camera.is_none()
                && let Some(index) = self.pending_camera
            {
                self.assign(slot, index);
            } else {
                self.select(slot);
            }
        }
        if let Some(error) = camera.and_then(|index| self.failures.get(&index)) {
            response.on_hover_text(error);
        }
    }

    fn page_count(&self) -> usize {
        self.settings
            .slots
            .len()
            .div_ceil(self.settings.layout)
            .max(1)
    }

    fn page(&self) -> usize {
        (self.selected / self.settings.layout).min(self.page_count() - 1)
    }

    fn grid_columns(&self) -> usize {
        match self.settings.layout {
            2 | 4 => 2,
            6 => 3,
            _ => 4,
        }
    }

    fn move_grid_selection(&mut self, horizontal: bool, delta: isize) {
        let layout = self.settings.layout;
        let columns = self.grid_columns();
        let rows = layout / columns;
        let cell = self.selected % layout;
        let row = cell / columns;
        let column = cell % columns;
        let (length, offset) = if horizontal {
            (columns, column)
        } else {
            (rows, row)
        };
        let limit = self.page_count() * length;
        let mut position = self.page() * length + offset;

        while let Some(next) = position
            .checked_add_signed(delta)
            .filter(|&next| next < limit)
        {
            position = next;
            let slot = if horizontal {
                position / columns * layout + row * columns + position % columns
            } else {
                position * columns + column
            };
            if self.slot(slot).is_some() {
                self.select(slot);
                return;
            }
        }
    }

    fn grid_keyboard(&mut self, context: &egui::Context) {
        if context.memory(egui::Memory::any_popup_open) {
            return;
        }
        for (key, horizontal, delta) in [
            (egui::Key::ArrowLeft, true, -1),
            (egui::Key::ArrowRight, true, 1),
            (egui::Key::ArrowUp, false, -1),
            (egui::Key::ArrowDown, false, 1),
        ] {
            if context.input_mut(|input| {
                input.modifiers.is_none() && input.consume_key(egui::Modifiers::NONE, key)
            }) {
                self.move_grid_selection(horizontal, delta);
            }
        }
    }

    fn turn_page(&mut self, delta: isize) {
        let current = self.page();
        let page = current
            .saturating_add_signed(delta)
            .min(self.page_count() - 1);
        if page != current {
            self.focus_started = None;
            let start = page * self.settings.layout;
            let slot = (start..start + self.settings.layout)
                .find(|&slot| self.slot(slot).is_some())
                .unwrap_or(start);
            self.select(slot);
        }
    }

    fn grid_gestures(&mut self, ui: &egui::Ui) {
        let bounds = ui.available_rect_before_wrap();
        ui.input(|input| {
            let scroll = input.raw_scroll_delta;
            if !input
                .pointer
                .hover_pos()
                .is_some_and(|position| bounds.contains(position))
            {
                self.grid_scroll_x = 0.0;
            } else if scroll.x.abs() > scroll.y.abs() {
                self.grid_scroll_x += scroll.x;
                if self.grid_scroll_x.abs() >= 90.0 {
                    self.turn_page(if self.grid_scroll_x < 0.0 { 1 } else { -1 });
                    self.grid_scroll_x = 0.0;
                }
            }
            for event in &input.events {
                let egui::Event::Touch { id, phase, pos, .. } = *event else {
                    continue;
                };
                if phase == egui::TouchPhase::Start && bounds.contains(pos) {
                    self.grid_touch = Some((id, pos));
                }
                if let Some((active, start)) = self.grid_touch
                    && active == id
                {
                    if phase == egui::TouchPhase::End {
                        let movement = pos - start;
                        if movement.x.abs() >= 64.0 && movement.x.abs() > movement.y.abs() * 1.5 {
                            self.turn_page(if movement.x < 0.0 { 1 } else { -1 });
                        }
                    }
                    if matches!(phase, egui::TouchPhase::End | egui::TouchPhase::Cancel) {
                        self.grid_touch = None;
                    }
                }
            }
        });
    }

    fn grid(&mut self, context: &egui::Context) {
        let single = self.focus_started.is_some() || self.view == View::Playback;
        let inset = if single { 0 } else { 4 };
        let mut visible = HashSet::new();
        egui::CentralPanel::default()
            .frame(egui::Frame::NONE.fill(VIDEO).inner_margin(inset))
            .show(context, |ui| {
                if single {
                    self.paint_tile(ui, self.selected, ui.available_size(), &mut visible);
                    if self.view == View::Live
                        && self
                            .focus_started
                            .is_some_and(|started| started.elapsed() < Duration::from_secs(3))
                    {
                        let start = self.page() * self.settings.layout;
                        visible.extend(
                            (start..start + self.settings.layout)
                                .filter_map(|slot| self.slot(slot)),
                        );
                    }
                    return;
                }
                if self.camera_count() == 0 {
                    ui.centered_and_justified(|ui| {
                        if ui
                            .button(RichText::new("Add a recorder or camera").size(19.0))
                            .clicked()
                        {
                            self.open_devices();
                        }
                    });
                    return;
                }
                self.grid_gestures(ui);
                let layout = self.settings.layout;
                let columns = self.grid_columns();
                let view_rows = layout / columns;
                let gap = 3.0;
                ui.spacing_mut().item_spacing = egui::vec2(gap, gap);
                let height = ((ui.available_height() - gap * (view_rows - 1) as f32)
                    / view_rows as f32)
                    .max(1.0);
                let width =
                    ((ui.available_width() - gap * (columns - 1) as f32) / columns as f32).max(1.0);
                let start = self.page() * layout;
                for row in (start..start + layout).step_by(columns) {
                    ui.horizontal(|ui| {
                        for slot in row..row + columns {
                            self.paint_tile(ui, slot, egui::vec2(width, height), &mut visible);
                        }
                    });
                }
            });
        if self.view == View::Playback
            && let Some(index) = self.slot(self.selected)
        {
            visible.insert(index);
        }
        for (_, tile) in self.tiles.extract_if(|index, _| !visible.contains(index)) {
            tile.player.stop_async();
        }
    }

    fn controls(&mut self, context: &egui::Context) {
        egui::TopBottomPanel::bottom("controls")
            .frame(
                egui::Frame::NONE
                    .fill(PANEL)
                    .inner_margin(egui::Margin::symmetric(14, 9)),
            )
            .show(context, |ui| {
                self.control_contents(ui);
            });
    }

    fn control_contents(&mut self, ui: &mut egui::Ui) {
        let current = self.slot(self.selected);
        ui.horizontal_wrapped(|ui| {
            ui.add_enabled_ui(current.is_some(), |ui| {
                let Some(index) = current else { return };
                if ui
                    .button(if self.unmuted == Some(index) {
                        "Mute audio"
                    } else {
                        "Unmute audio"
                    })
                    .clicked()
                {
                    if let Some(previous) = self.unmuted.take() {
                        if let Some(tile) = self.tiles.get(&previous) {
                            tile.player.mute(true);
                        }
                        if let Some(recorder) = self.recordings.get(&previous) {
                            recorder.mute_audio(true);
                        }
                        if previous != index {
                            self.unmuted = Some(index);
                        }
                    } else {
                        self.unmuted = Some(index);
                    }
                    if let Some(tile) = self.tiles.get(&index) {
                        tile.player.mute(self.unmuted != Some(index));
                    }
                    if let Some(recorder) = self.recordings.get(&index) {
                        recorder.mute_audio(self.unmuted != Some(index));
                    }
                }
                if self.focus_started.is_some() && self.view == View::Live {
                    ui.add_enabled(false, egui::Button::new("Talk"))
                        .on_disabled_hover_text(
                            "Two-way microphone audio is unavailable on this connection",
                        );
                    ui.add_enabled(false, egui::Button::new("Light"))
                        .on_disabled_hover_text(
                            "Camera light control is unavailable on this connection",
                        );
                }
                if self.view == View::Live
                    && ui
                        .button(
                            if self.disabled.contains(&index) || self.failures.contains_key(&index)
                            {
                                "Start live"
                            } else {
                                "Stop live"
                            },
                        )
                        .clicked()
                {
                    if self.disabled.remove(&index) || self.failures.remove(&index).is_some() {
                        self.failures.remove(&index);
                    } else {
                        self.disabled.insert(index);
                        self.tiles.remove(&index);
                    }
                }
                if ui.button("Snapshot").clicked() {
                    let result = self
                        .tiles
                        .get(&index)
                        .and_then(|tile| tile.frame.as_ref())
                        .context("Wait until the camera displays an image")
                        .and_then(|frame| {
                            player::snapshot(frame, &Settings::directory()?.join("snapshots"))
                        });
                    self.status = match result {
                        Ok(path) => format!("Saved {}", path.display()),
                        Err(error) => error.to_string(),
                    };
                }
                let record_label = if self.finishing.contains(&index) {
                    "Finalizing…"
                } else if self.recordings.contains_key(&index) {
                    "Stop recording"
                } else if self.view == View::Playback {
                    "Record playback"
                } else {
                    "Record video"
                };
                if ui
                    .add_enabled(
                        !self.finishing.contains(&index)
                            && (self.view == View::Live
                                || self.recordings.contains_key(&index)
                                || self
                                    .tiles
                                    .get(&index)
                                    .is_some_and(|tile| tile.archive && tile.frame.is_some())),
                        egui::Button::new(record_label),
                    )
                    .clicked()
                    && let Err(error) = self.toggle_record(index)
                {
                    self.status = error.to_string();
                }
            });
        });
        if self.view == View::Playback {
            self.timeline(ui, current);
        }
        if !self.status.is_empty() {
            ui.label(RichText::new(&self.status).small().color(MUTED));
        }
    }

    fn timeline(&mut self, ui: &mut egui::Ui, index: Option<usize>) {
        ui.separator();
        let playhead = self.playback_second();
        ui.horizontal_wrapped(|ui| {
            if let Some(tile) = index
                .and_then(|index| self.tiles.get_mut(&index))
                .filter(|tile| tile.archive)
            {
                let applied = tile.player.playback_rate();
                if let Some((requested, until)) = self.pending_speed {
                    if (applied - requested).abs() < 0.01 {
                        self.pending_speed = None;
                        if self.status.starts_with("Playback stayed at ") {
                            self.status.clear();
                        }
                    } else if !tile.player.paused && Instant::now() >= until {
                        self.status = format!(
                            "Playback stayed at {applied:.0}× after requesting {requested:.0}×."
                        );
                        self.pending_speed = None;
                    }
                }
                if ui
                    .button(if tile.player.paused {
                        "Resume"
                    } else {
                        "Pause"
                    })
                    .clicked()
                {
                    if let Err(error) = tile.player.pause(!tile.player.paused) {
                        self.status = error.to_string();
                    } else if !tile.player.paused
                        && let Some((rate, _)) = self.pending_speed
                    {
                        self.pending_speed = Some((rate, Instant::now() + Duration::from_secs(4)));
                    }
                }
                let selected = self.pending_speed.map_or(applied, |(rate, _)| rate);
                let mut rate = selected;
                egui::ComboBox::from_id_salt("playback-rate")
                    .selected_text(if self.pending_speed.is_some() {
                        format!("{rate:.0}×…")
                    } else {
                        format!("{rate:.0}×")
                    })
                    .width(54.0)
                    .show_ui(ui, |ui| {
                        for speed in [1.0, 2.0, 4.0, 8.0] {
                            ui.selectable_value(&mut rate, speed, format!("{speed:.0}×"));
                        }
                    });
                if rate != selected {
                    match tile.player.seek(tile.player.position(), rate) {
                        Ok(()) => {
                            self.pending_speed =
                                Some((rate, Instant::now() + Duration::from_secs(4)))
                        }
                        Err(error) => self.status = error.to_string(),
                    }
                }
                ui.separator();
            }
            if self.archive_loading {
                ui.spinner();
            }
            ui.label(RichText::new(clock(playhead)).monospace().color(ACCENT));
            ui.separator();
            self.date_picker(ui, index, playhead);
            if ui.button("Go live").clicked() {
                self.go_live();
            }
        });
        if self.view == View::Playback {
            self.coverage(ui, index);
        }
    }

    fn date_picker(&mut self, ui: &mut egui::Ui, index: Option<usize>, playhead: u32) {
        let current = NaiveDate::parse_from_str(&self.date, "%Y-%m-%d")
            .unwrap_or_else(|_| Local::now().date_naive());
        let mut day = None;
        if ui.button("‹").on_hover_text("Previous day").clicked() {
            day = current.pred_opt();
        }
        ui.menu_button(current.format("%a, %-d %b %Y").to_string(), |ui| {
            if let Some(date) = self.calendar(ui, current) {
                day = Some(date);
                ui.close_menu();
            }
            let field = ui.add(
                egui::TextEdit::singleline(&mut self.date_entry)
                    .desired_width(114.0)
                    .hint_text("YYYY-MM-DD"),
            );
            if ui.button("Open date").clicked()
                || field.lost_focus() && ui.input(|input| input.key_pressed(egui::Key::Enter))
            {
                match NaiveDate::parse_from_str(&self.date_entry, "%Y-%m-%d") {
                    Ok(date) => {
                        day = Some(date);
                        ui.close_menu();
                    }
                    Err(_) => self.status = "Enter the date as YYYY-MM-DD.".into(),
                }
            }
        });
        if ui.button("›").on_hover_text("Next day").clicked() {
            day = current.succ_opt();
        }
        if let (Some(index), Some(day)) = (index, day) {
            self.date = day.to_string();
            self.date_entry.clear();
            self.seconds = playhead;
            self.open_archive_day(index);
        }
    }

    fn calendar(&self, ui: &mut egui::Ui, current: NaiveDate) -> Option<NaiveDate> {
        let id = ui.id().with("calendar-month");
        let mut month = ui
            .data_mut(|data| data.get_temp::<NaiveDate>(id))
            .unwrap_or_else(|| current.with_day(1).unwrap_or(current));
        ui.horizontal(|ui| {
            if ui.button("‹").on_hover_text("Previous month").clicked() {
                month = month
                    .checked_sub_months(chrono::Months::new(1))
                    .unwrap_or(month);
            }
            ui.label(RichText::new(month.format("%B %Y").to_string()).strong());
            if ui.button("›").on_hover_text("Next month").clicked() {
                month = month
                    .checked_add_months(chrono::Months::new(1))
                    .unwrap_or(month);
            }
        });
        ui.data_mut(|data| data.insert_temp(id, month));
        let mut selected = None;
        egui::Grid::new("calendar-days")
            .min_col_width(29.0)
            .show(ui, |ui| {
                for day in ["Su", "Mo", "Tu", "We", "Th", "Fr", "Sa"] {
                    ui.label(RichText::new(day).small().color(MUTED));
                }
                ui.end_row();
                let lead = i64::from(month.weekday().num_days_from_sunday());
                for cell in 0..42 {
                    let day = month.checked_add_signed(chrono::Duration::days(cell - lead));
                    if let Some(day) = day.filter(|day| day.month() == month.month()) {
                        if ui
                            .selectable_label(day == current, day.day().to_string())
                            .clicked()
                        {
                            selected = Some(day);
                        }
                    } else {
                        ui.label("");
                    }
                    if cell % 7 == 6 {
                        ui.end_row();
                    }
                }
            });
        selected
    }

    fn coverage(&mut self, ui: &mut egui::Ui, index: Option<usize>) {
        let day = NaiveDate::parse_from_str(&self.date, "%Y-%m-%d").ok();
        let start = self.timeline_start;
        let span = self.timeline_span;
        let end = start + span;
        let (rect, response) = ui.allocate_exact_size(
            egui::vec2(ui.available_width(), 38.0),
            Sense::click_and_drag(),
        );
        let track =
            egui::Rect::from_min_max(rect.left_top() + egui::vec2(0.0, 18.0), rect.right_bottom());
        ui.painter().rect_filled(track, 3, VIDEO);
        let x = |second: u32| {
            rect.left() + rect.width() * (second.clamp(start, end) - start) as f32 / span as f32
        };
        if let (Some(index), Some(day)) = (index, day) {
            let draw = |range: devices::ArchiveRange, color| {
                if let Some((first, last)) = range_seconds(day, range)
                    && last > start
                    && first < end
                {
                    let left = x(first);
                    let right = x(last).max(left + 1.0).min(track.right());
                    ui.painter().rect_filled(
                        egui::Rect::from_min_max(
                            egui::pos2(left, track.top()),
                            egui::pos2(right, track.bottom()),
                        ),
                        1,
                        color,
                    );
                }
            };
            if self.archive_day == Some((index, day)) {
                for range in &self.archive_ranges {
                    draw(*range, ARCHIVE);
                }
            }
            for range in self.local_archive_ranges(index) {
                draw(range, LOCAL_CLIP);
            }
        }
        let divisions = if span == 86_400 && rect.width() > 720.0 {
            12
        } else {
            6
        };
        for tick in 0..=divisions {
            let second = start + span * tick / divisions;
            let align = if tick == 0 {
                egui::Align2::LEFT_TOP
            } else if tick == divisions {
                egui::Align2::RIGHT_TOP
            } else {
                egui::Align2::CENTER_TOP
            };
            ui.painter().text(
                egui::pos2(x(second), rect.top()),
                align,
                &clock(second)[..5],
                egui::FontId::monospace(11.0),
                MUTED,
            );
            if tick > 0 && tick < divisions {
                ui.painter().vline(
                    x(second),
                    track.y_range(),
                    Stroke::new(1.0_f32, Color32::from_black_alpha(45)),
                );
            }
        }
        let seek = !self.archive_loading && (response.drag_stopped() || response.clicked());
        if (response.dragged() || seek)
            && let Some(pointer) = response.interact_pointer_pos()
        {
            self.seconds = (start
                + (((pointer.x - rect.left()) / rect.width()).clamp(0.0, 1.0) * span as f32)
                    as u32)
                .min(86_399);
        }
        if seek
            && index.is_some()
            && let Err(error) = self.playback()
        {
            self.status = error.to_string();
        }
        let playhead = if response.dragged() {
            self.seconds
        } else {
            self.playback_second()
        };
        if (start..=end).contains(&playhead) {
            ui.painter().vline(
                x(playhead),
                track.y_range(),
                Stroke::new(2.0_f32, Color32::WHITE),
            );
        }
        ui.horizontal(|ui| {
            ui.label(RichText::new("● Recorder").small().color(ARCHIVE));
            ui.label(RichText::new("● Local clip").small().color(LOCAL_CLIP));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                for (length, label) in [(600, "10 min"), (3600, "1 h"), (86_400, "24 h")] {
                    if ui.selectable_label(span == length, label).clicked() {
                        self.timeline_span = length;
                        self.timeline_start = playhead / length * length;
                    }
                }
                if span < 86_400 {
                    if ui
                        .add_enabled(end < 86_400, egui::Button::new("›"))
                        .on_hover_text("Next timeline window")
                        .clicked()
                    {
                        self.timeline_start = end;
                    }
                    if ui
                        .add_enabled(start > 0, egui::Button::new("‹"))
                        .on_hover_text("Previous timeline window")
                        .clicked()
                    {
                        self.timeline_start = start.saturating_sub(span);
                    }
                }
            });
        });
    }
}

impl eframe::App for Viewer {
    fn on_exit(&mut self, _: Option<&eframe::glow::Context>) {
        for recorder in self.recordings.values_mut() {
            let _ = recorder.stop();
        }
        let deadline = std::time::Instant::now() + Duration::from_secs(8);
        while !self.recordings.is_empty() && std::time::Instant::now() < deadline {
            self.poll_recordings();
            std::thread::sleep(Duration::from_millis(25));
        }
    }

    fn update(&mut self, context: &egui::Context, _frame: &mut eframe::Frame) {
        self.process_workers();
        self.poll_recordings();
        if !context.wants_keyboard_input()
            && context.input(|input| input.key_pressed(egui::Key::Escape))
        {
            if self.input.show {
                self.input.show = false;
            } else {
                self.back_to_grid();
            }
        }

        egui::TopBottomPanel::top("navigation")
            .frame(
                egui::Frame::NONE
                    .fill(PANEL)
                    .inner_margin(egui::Margin::symmetric(15, 8)),
            )
            .show(context, |ui| {
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Lumen").size(22.0).strong());
                    ui.label(RichText::new("NVR").small().color(ACCENT));
                    ui.separator();
                    if ui
                        .selectable_label(!self.input.show && self.view == View::Live, "Live")
                        .clicked()
                    {
                        self.input.show = false;
                        self.go_live();
                    }
                    if ui
                        .add_enabled(
                            self.slot(self.selected).is_some(),
                            egui::Button::new("Playback")
                                .selected(!self.input.show && self.view == View::Playback),
                        )
                        .clicked()
                    {
                        self.input.show = false;
                        self.enter_playback();
                    }
                    if ui.selectable_label(self.input.show, "Devices").clicked() && !self.input.show
                    {
                        self.open_devices();
                    }
                });
            });

        if self.input.show {
            self.devices_workspace(context);
        } else {
            let grid = self.view == View::Live && self.focus_started.is_none();
            if grid {
                self.grid_keyboard(context);
            }
            if grid && !context.wants_keyboard_input() {
                if context.input(|input| input.key_pressed(egui::Key::PageUp)) {
                    self.turn_page(-1);
                }
                if context.input(|input| input.key_pressed(egui::Key::PageDown)) {
                    self.turn_page(1);
                }
            }
            self.sources(context);
            self.workspace_toolbar(context, grid);
            if grid {
                self.grid_footer(context);
            } else {
                self.controls(context);
            }
            self.grid(context);
        }
        if self.tiles.values().any(|tile| !tile.player.paused) {
            // Sample the latest frame from each feed on one shared refresh cadence.
            // egui subtracts predicted_dt when turning a delay into a timer.
            let interval = if self.focus_started.is_some() || self.view == View::Playback {
                Duration::from_secs_f64(1.0 / 60.0)
            } else {
                Duration::from_secs_f64(1.0 / 30.0)
            };
            let prediction = context
                .input(|input| Duration::try_from_secs_f32(input.predicted_dt).unwrap_or_default());
            context.request_repaint_after(interval + prediction);
        } else if self.input.saving
            || self.input.scanning
            || self.archive_loading
            || !self.recordings.is_empty()
        {
            context.request_repaint_after(Duration::from_millis(150));
        }
    }
}

fn video_rect(area: egui::Rect, source: Vec2, fit: bool) -> (egui::Rect, egui::Rect) {
    if source.x <= 0.0 || source.y <= 0.0 || area.width() <= 0.0 || area.height() <= 0.0 {
        return (
            area,
            egui::Rect::from_min_max(egui::Pos2::ZERO, egui::pos2(1.0, 1.0)),
        );
    }
    let horizontal = area.width() / source.x;
    let vertical = area.height() / source.y;
    // Keep both upper corners visible because the camera can put its clock in either.
    if fit || horizontal < vertical {
        let image = egui::Rect::from_center_size(area.center(), source * horizontal.min(vertical));
        (
            image,
            egui::Rect::from_min_max(egui::Pos2::ZERO, egui::pos2(1.0, 1.0)),
        )
    } else {
        let scale = horizontal.max(vertical);
        // Crop vertically from the bottom when the tile is wider than the video.
        let uv = egui::Rect::from_min_size(
            egui::Pos2::ZERO,
            (area.size() / scale / source).min(Vec2::splat(1.0)),
        );
        (area, uv)
    }
}

fn clock(seconds: u32) -> String {
    format!(
        "{:02}:{:02}:{:02}",
        seconds / 3600,
        seconds % 3600 / 60,
        seconds % 60
    )
}

fn range_seconds(day: NaiveDate, range: devices::ArchiveRange) -> Option<(u32, u32)> {
    let midnight = day.and_hms_opt(0, 0, 0)?;
    let second = |time: chrono::NaiveDateTime| {
        time.signed_duration_since(midnight)
            .num_seconds()
            .clamp(0, 86_400) as u32
    };
    let start = second(range.start);
    let end = second(range.end);
    (start < end).then_some((start, end))
}

fn archive_start(
    day: NaiveDate,
    requested: u32,
    ranges: impl Iterator<Item = devices::ArchiveRange>,
) -> Option<u32> {
    let mut next = None;
    let mut latest = None;
    for (start, end) in ranges.filter_map(|range| range_seconds(day, range)) {
        if (start..end).contains(&requested) {
            return Some(requested);
        }
        if start > requested {
            next = Some(next.map_or(start, |value: u32| value.min(start)));
        }
        if latest.is_none_or(|(_, prior_end)| prior_end < end) {
            latest = Some((start, end));
        }
    }
    next.or_else(|| latest.map(|(start, end)| start.max(end.saturating_sub(60))))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn autoplay_keeps_the_clock_time_on_a_full_day_and_falls_back_inside_available_footage() {
        let day = NaiveDate::from_ymd_opt(2026, 11, 28).unwrap();
        let midnight = day.and_hms_opt(0, 0, 0).unwrap();
        let range = |start, end| devices::ArchiveRange {
            start: midnight + chrono::Duration::seconds(start),
            end: midnight + chrono::Duration::seconds(end),
        };
        assert_eq!(
            archive_start(day, 19_808, [range(0, 86_400)].into_iter()),
            Some(19_808)
        );
        assert_eq!(
            archive_start(day, 19_808, [range(0, 7200)].into_iter()),
            Some(7140)
        );
        assert_eq!(
            archive_start(
                day,
                1800,
                [range(7200, 10_800), range(3600, 5400)].into_iter()
            ),
            Some(3600)
        );
        assert_eq!(
            archive_start(day, 1800, [range(-7200, 0)].into_iter()),
            None
        );
    }

    #[test]
    fn outdated_archive_responses_cannot_replace_the_current_day() {
        let ctx = egui::Context::default();
        let mut viewer = Viewer::new(vec!["rtsp://127.0.0.1/fixture".into()], ctx);
        let date = NaiveDate::from_ymd_opt(2026, 11, 28).unwrap();
        viewer.view = View::Playback;
        viewer.archive_day = Some((0, date));
        viewer.archive_loading = true;
        viewer.archive_request = 3;
        viewer
            .work
            .send(Work::Archive(1, 0, date, Err(anyhow::anyhow!("outdated"))))
            .unwrap();
        viewer.process_workers();
        assert!(viewer.archive_loading);
        assert_eq!(viewer.archive_day, Some((0, date)));
    }

    #[test]
    fn fill_has_no_inset_keeps_the_timestamp_edge_and_preserves_aspect() {
        let area = egui::Rect::from_min_size(egui::pos2(8.0, 4.0), egui::vec2(480.0, 270.0));
        let source = egui::vec2(640.0, 480.0);
        let (draw, uv) = video_rect(area, source, false);
        assert_eq!(draw, area);
        assert_eq!(uv.min, egui::Pos2::ZERO);
        assert_eq!(uv.width(), 1.0);
        assert_eq!(uv.height(), 0.75);
        let (draw, uv) = video_rect(area, source, true);
        assert_eq!(draw.size(), egui::vec2(360.0, 270.0));
        assert_eq!(uv.size(), Vec2::splat(1.0));
        let narrow = egui::Rect::from_min_size(area.min, egui::vec2(240.0, 270.0));
        let (draw, uv) = video_rect(narrow, source, false);
        assert_eq!(draw.size(), egui::vec2(240.0, 180.0));
        assert_eq!(uv.size(), Vec2::splat(1.0));
    }

    #[test]
    fn camera_focus_ignores_a_replayed_click_and_leaves_the_window_mode_alone() {
        let ctx = egui::Context::default();
        let mut viewer = Viewer::new(vec!["rtsp://127.0.0.1/fixture".into()], ctx.clone());
        for (time, active) in [(1.0, true), (1.0, true), (2.0, false)] {
            let output = ctx.run(egui::RawInput::default(), |_| viewer.toggle_focus(0, time));
            assert_eq!(viewer.focus_started.is_some(), active);
            let commands = &output.viewport_output[&egui::ViewportId::ROOT].commands;
            assert!(
                !commands
                    .iter()
                    .any(|command| matches!(command, egui::ViewportCommand::Fullscreen(_)))
            );
        }
    }

    #[test]
    fn first_timeline_click_requests_playback_with_no_archive_player() {
        let ctx = egui::Context::default();
        let mut viewer = Viewer::new(vec!["rtsp://127.0.0.1/fixture".into()], ctx.clone());
        viewer.view = View::Playback;
        let pos = egui::pos2(120.0, 20.0);
        for events in [
            vec![egui::Event::PointerMoved(pos)],
            vec![egui::Event::PointerButton {
                pos,
                button: egui::PointerButton::Primary,
                pressed: true,
                modifiers: egui::Modifiers::NONE,
            }],
            vec![egui::Event::PointerButton {
                pos,
                button: egui::PointerButton::Primary,
                pressed: false,
                modifiers: egui::Modifiers::NONE,
            }],
        ] {
            let _ = ctx.run(
                egui::RawInput {
                    events,
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| viewer.coverage(ui, Some(0)));
                },
            );
        }
        assert!(viewer.status.contains("Choose a local recording"));
        assert!(viewer.seconds > 0);
    }

    #[test]
    fn grid_arrow_keys_move_selection_and_skip_empty_tiles_across_pages() {
        let context = egui::Context::default();
        let sources = (0..9)
            .map(|index| format!("rtsp://127.0.0.1/{index}"))
            .collect();
        let mut viewer = Viewer::new(sources, context.clone());
        viewer.settings.slots[5] = None;
        use egui::Key::{ArrowDown, ArrowLeft, ArrowRight, ArrowUp};
        for (key, slot) in [
            (ArrowRight, 1),
            (ArrowDown, 3),
            (ArrowLeft, 2),
            (ArrowUp, 0),
            (ArrowUp, 0),
            (ArrowRight, 1),
            (ArrowRight, 4),
            (ArrowRight, 8),
            (ArrowDown, 8),
            (ArrowLeft, 4),
            (ArrowDown, 6),
            (ArrowUp, 4),
        ] {
            let event = |pressed| egui::Event::Key {
                key,
                physical_key: None,
                pressed,
                repeat: false,
                modifiers: egui::Modifiers::NONE,
            };
            let _ = context.run(
                egui::RawInput {
                    events: vec![event(true), event(false)],
                    ..Default::default()
                },
                |context| viewer.grid_keyboard(context),
            );
            assert_eq!(viewer.selected, slot, "{key:?}");
            assert_eq!(viewer.slot(slot), Some(slot));
        }
    }

    #[test]
    fn grid_swipe_pages_in_both_directions_and_clamps_at_the_ends() {
        let ctx = egui::Context::default();
        let sources = (0..9)
            .map(|index| format!("rtsp://127.0.0.1/{index}"))
            .collect();
        let mut viewer = Viewer::new(sources, ctx.clone());
        viewer.disabled.extend(0..9);
        assert_eq!(viewer.page_count(), 3);
        let swipe = |viewer: &mut Viewer, from, to| {
            let touch = |phase, x| egui::Event::Touch {
                device_id: egui::TouchDeviceId(0),
                id: egui::TouchId(0),
                phase,
                pos: egui::pos2(x, 180.0),
                force: None,
            };
            let _ = ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(800.0, 600.0),
                    )),
                    events: vec![
                        touch(egui::TouchPhase::Start, from),
                        touch(egui::TouchPhase::End, to),
                    ],
                    ..Default::default()
                },
                |ctx| viewer.grid(ctx),
            );
        };
        for (from, to, slot) in [
            (420.0, 250.0, 4),
            (420.0, 250.0, 8),
            (420.0, 250.0, 8),
            (250.0, 420.0, 4),
        ] {
            swipe(&mut viewer, from, to);
            assert_eq!(viewer.selected, slot);
        }
    }
}
