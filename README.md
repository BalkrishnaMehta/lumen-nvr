# Lumen NVR

Lumen NVR is a native Rust desktop viewer for network video recorders and IP cameras on Windows and Linux. It uses egui for the desktop interface and GStreamer for streaming, decoding, playback, and MP4 recording.

## Features

- Discover recorders and cameras on the local network, or add them by IP or RTSP URL. Connection modes include Dahua LAN/IP, ONVIF, and direct RTSP. The app can read the device serial and channels on supported devices.
- View 2, 4, 6, 8, or 16 cameras per page. Drag tiles to rearrange them, use the arrow keys to select cameras, and swipe or use Page Up and Page Down to change pages. Double-click a tile to expand it within the app.
- Mute or unmute camera audio, take PNG snapshots, and switch between main and substream profiles on supported Dahua live feeds. The quality selector displays the received resolution.
- Review Dahua recorder footage and local clips in a dedicated Playback view with a calendar, timeline scrubbing, and 24-hour, 1-hour, and 10-minute views. Playback starts at available footage when you enter the view or change dates.
- Pause, resume, and select 1×, 2×, 4×, or 8×. All four rates work on local clips. Dahua archive speeds depend on the recorder’s RTSP support, and the dropdown displays the rate the stream applied.
- Save live video and playback captures to MP4. Unmute before pressing **Record** to include the source audio when available. Starting muted saves video only. Muting during a recording silences a track that was enabled at the start.

Lumen stores credentials in Windows Credential Manager or Linux Secret Service. Your device settings, snapshots, and recordings are stored in the local application data directory. `NVR_VIEWER_DATA_DIR` can point to a different data directory.

P2P, ONVIF device archive playback, camera light control, and two-way talk are pending. Some Dahua recorders require a separate ONVIF account.

## Install and run a release

Download the archive for your platform from [GitHub Releases](https://github.com/BalkrishnaMehta/lumen-nvr/releases). Use the `SHA256SUMS` asset to verify the downloads. The archives use the system GStreamer installation.

### Windows 10 or 11, x64

1. Install the [GStreamer runtime](https://gstreamer.freedesktop.org/download/) for **Windows x86_64 MSVC**, version 1.24 or newer. Select the complete plugin installation so recording and common camera codecs are available.
2. Extract the Windows ZIP and open PowerShell in the extracted folder.
3. Start the app.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-windows.ps1
```

The launcher looks for GStreamer in the standard installation folders. For a custom installation, set `$env:GSTREAMER_ROOT_MSVC_X86_64` to the folder containing `bin` and `lib` before starting it.

### Ubuntu 24.04, x64

Install runtime packages, extract the archive, and run the executable from a graphical session. The system needs an OpenGL-capable X11 or Wayland session. GNOME Keyring provides the Secret Service backend on desktops that lack one.

```bash
sudo apt update
sudo apt install libegl1 libgl1 libxkbcommon0 gnome-keyring \
  gstreamer1.0-tools gstreamer1.0-plugins-base gstreamer1.0-plugins-good \
  gstreamer1.0-plugins-bad gstreamer1.0-plugins-ugly gstreamer1.0-libav \
  gstreamer1.0-x gstreamer1.0-gl gstreamer1.0-pulseaudio

tar -xzf lumen-nvr-v0.1.0-linux-x64.tar.gz
cd lumen-nvr-v0.1.0-linux-x64
./nvr-viewer
```

The Linux archive targets Ubuntu 24.04 x64. On another distribution, install equivalent packages and build from source if the archive’s shared libraries are incompatible.

### Add your first recorder

1. Open **Devices**. The viewer scans the local network. Select a result or enter the recorder’s IP address or hostname.
2. Choose **Dahua LAN/IP** or **ONVIF**, enter the device credentials, and use **Test connection**. For **Direct RTSP**, enter the full RTSP URL and put credentials in the separate fields.
3. Choose **Add device** to save it and open the live grid. If a Dahua recorder cannot enumerate channels, set an explicit channel count.

## Build from source

Clone the repository with [GitHub CLI](https://cli.github.com/) using an account with repository access. Install [Rust](https://rustup.rs/) 1.91 or newer.

```text
gh repo clone BalkrishnaMehta/lumen-nvr
cd lumen-nvr
```

### Windows build

Install Visual Studio Build Tools with **Desktop development with C++**, the GStreamer **x86_64 MSVC runtime and development packages** from the same GStreamer version, and `pkg-config` or `pkgconf`. For example, install `mingw-w64-ucrt-x86_64-pkgconf` from the MSYS2 UCRT64 shell with `pacman -S mingw-w64-ucrt-x86_64-pkgconf`. Use the MSVC Rust toolchain.

```powershell
$gst = 'C:\Program Files\gstreamer\1.0\msvc_x86_64' # Change to your installation folder
$env:GSTREAMER_ROOT_MSVC_X86_64 = $gst
$env:Path = "$gst\bin;$env:Path"
$env:PKG_CONFIG = 'C:\msys64\ucrt64\bin\pkg-config.exe' # Change if needed
$env:PKG_CONFIG_PATH = "$gst\lib\pkgconfig"
cargo build --release --locked
.\run-windows.ps1
```

The resulting executable is `target\release\nvr-viewer.exe`.

### Linux build

Install the runtime packages listed above, plus the headers and other build dependencies.

```bash
sudo apt install build-essential pkg-config libgstreamer1.0-dev \
  libgstreamer-plugins-base1.0-dev libdbus-1-dev libegl-dev libgl-dev libxkbcommon-dev
cargo build --release --locked
./target/release/nvr-viewer
```

### Verify a build

```bash
cargo fmt --check
cargo test --release --locked
cargo run --release --locked -- --demo --headless --duration 5
```

The demo is a synthetic four-tile compositor check. The desktop viewer limits preview resolution by layout and releases feeds on pages you leave. Performance varies with the number of active feeds, source resolution and codec, available hardware decoding, and network conditions.

To test feeds from a local file, put one RTSP or RTSPS URL per line in `cameras.txt`. Blank lines and lines beginning with `#` are skipped. Keep the file private if it contains credentials.

```bash
cargo run --release --locked -- --desktop --sources cameras.txt
cargo run --release --locked -- --sources cameras.txt --headless --duration 10
cargo run --release --locked -- --sources cameras.txt --record-dir recordings
```

The last command runs the segmented, video-only diagnostic recorder. Press Ctrl+C to finalize its current segment. Use the desktop **Record** button when you want to include camera audio.
