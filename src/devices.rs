use std::{
    collections::BTreeMap,
    fs,
    io::Read,
    net::{Ipv4Addr, UdpSocket},
    path::PathBuf,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, anyhow, bail, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};
use url::Url;
use uuid::Uuid;

#[derive(Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum Mode {
    #[default]
    Dahua,
    Onvif,
    Rtsp,
}

impl Mode {
    pub fn label(self) -> &'static str {
        match self {
            Self::Dahua => "Dahua LAN / IP",
            Self::Onvif => "ONVIF",
            Self::Rtsp => "Direct RTSP",
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Camera {
    pub name: String,
    pub uri: String,
    pub channel: u16,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StreamQuality {
    Sd,
    Hd,
}

impl StreamQuality {
    pub fn label(self) -> &'static str {
        match self {
            Self::Sd => "SD",
            Self::Hd => "HD",
        }
    }

    fn subtype(self) -> &'static str {
        match self {
            Self::Sd => "1",
            Self::Hd => "0",
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Device {
    pub id: Uuid,
    pub name: String,
    pub address: String,
    pub serial: String,
    pub username: String,
    pub mode: Mode,
    pub cameras: Vec<Camera>,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub devices: Vec<Device>,
    pub layout: usize,
    pub slots: Vec<Option<usize>>,
    pub clips: Vec<crate::player::Clip>,
}

impl Settings {
    pub fn directory() -> Result<PathBuf> {
        if let Some(path) = std::env::var_os("NVR_VIEWER_DATA_DIR") {
            return Ok(path.into());
        }
        directories::ProjectDirs::from("org", "NVR", "NVR Viewer")
            .map(|dirs| dirs.data_local_dir().into())
            .context("Could not locate the application data folder")
    }

    pub fn load() -> Result<Self> {
        let path = Self::directory()?.join("workspace.json");
        match fs::read(path) {
            Ok(bytes) => Ok(serde_json::from_slice(&bytes)?),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(Self::default()),
            Err(error) => Err(error.into()),
        }
    }

    pub fn save(&self) -> Result<()> {
        let directory = Self::directory()?;
        fs::create_dir_all(&directory)?;
        let temporary = directory.join(format!(".{}.tmp", Uuid::new_v4()));
        fs::write(&temporary, serde_json::to_vec_pretty(self)?)?;
        if let Err(error) = fs::rename(&temporary, directory.join("workspace.json")) {
            let _ = fs::remove_file(temporary);
            return Err(error.into());
        }
        Ok(())
    }
}

impl Device {
    fn credential(&self) -> Result<keyring::Entry> {
        Ok(keyring::Entry::new("NVR Viewer", &self.id.to_string())?)
    }

    pub fn set_password(&self, password: &str) -> Result<()> {
        if !password.is_empty() {
            self.credential()?
                .set_password(password)
                .context("Could not save the password in the system credential store")?;
        }
        Ok(())
    }

    pub fn password(&self) -> Result<String> {
        match self.credential()?.get_password() {
            Ok(value) => Ok(value),
            Err(keyring::Error::NoEntry) => Ok(String::new()),
            Err(error) => Err(error.into()),
        }
    }

    pub fn stream(&self, camera: &Camera, password: &str) -> Result<Url> {
        authenticated_uri(&camera.uri, &self.username, password)
    }

    pub fn live_quality(&self, camera: &Camera) -> Option<StreamQuality> {
        if self.mode != Mode::Dahua {
            return None;
        }
        let uri = Url::parse(&camera.uri).ok()?;
        if uri.path() != "/cam/realmonitor" {
            return None;
        }
        uri.query_pairs()
            .find_map(|(key, value)| match (key.as_ref(), value.as_ref()) {
                ("subtype", "0") => Some(StreamQuality::Hd),
                ("subtype", "1") => Some(StreamQuality::Sd),
                _ => None,
            })
    }

    pub fn live_stream(
        &self,
        camera: &Camera,
        password: &str,
        quality: Option<StreamQuality>,
    ) -> Result<Url> {
        let mut uri = self.stream(camera, password)?;
        if let Some(quality) = quality
            && self.live_quality(camera).is_some()
        {
            let pairs = uri
                .query_pairs()
                .into_owned()
                .map(|(key, value)| {
                    let value = if key == "subtype" {
                        quality.subtype().into()
                    } else {
                        value
                    };
                    (key, value)
                })
                .collect::<Vec<_>>();
            uri.query_pairs_mut().clear().extend_pairs(&pairs);
        }
        Ok(uri)
    }

    pub fn replay(
        &self,
        camera: &Camera,
        start: chrono::NaiveDateTime,
        password: &str,
    ) -> Result<Url> {
        ensure!(
            self.mode == Mode::Dahua,
            "This connection exposes live video. Choose a local recording for playback."
        );
        let mut url = authenticated_uri(&camera.uri, &self.username, password)?;
        url.set_path("/cam/playback");
        url.set_query(None);
        let end = start
            .date()
            .and_hms_opt(23, 59, 59)
            .context("Invalid end time")?;
        ensure!(start < end, "Choose a time before the end of the day");
        url.query_pairs_mut()
            .append_pair("channel", &camera.channel.to_string())
            .append_pair("starttime", &start.format("%Y_%m_%d_%H_%M_%S").to_string())
            .append_pair("endtime", &end.format("%Y_%m_%d_%H_%M_%S").to_string());
        Ok(url)
    }
}

fn authenticated_uri(uri: &str, user: &str, password: &str) -> Result<Url> {
    let mut url = Url::parse(uri).context("Invalid stream URL")?;
    ensure!(
        matches!(url.scheme(), "rtsp" | "rtsps") && url.host().is_some(),
        "Enter an RTSP or RTSPS URL with a host"
    );
    url.set_username(user)
        .map_err(|_| anyhow!("Invalid stream user"))?;
    url.set_password((!password.is_empty()).then_some(password))
        .map_err(|_| anyhow!("Invalid stream password"))?;
    Ok(url)
}

#[derive(Clone)]
pub struct Discovery {
    pub address: String,
    pub endpoint: String,
    pub name: String,
}

pub fn discover() -> Result<Vec<Discovery>> {
    let probe = format!(
        r#"<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:n="http://www.onvif.org/ver10/network/wsdl"><s:Header><a:MessageID>urn:uuid:{}</a:MessageID><a:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</a:To><a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</a:Action></s:Header><s:Body><d:Probe><d:Types>n:NetworkVideoTransmitter</d:Types></d:Probe></s:Body></s:Envelope>"#,
        Uuid::new_v4()
    );
    let mut sockets = Vec::new();
    for ip in if_addrs::get_if_addrs()?
        .into_iter()
        .filter_map(|interface| match interface.ip() {
            std::net::IpAddr::V4(ip) if !ip.is_loopback() && !ip.is_unspecified() => Some(ip),
            _ => None,
        })
        .chain([Ipv4Addr::UNSPECIFIED])
    {
        if let Ok(socket) = UdpSocket::bind((ip, 0)) {
            socket.set_multicast_ttl_v4(1)?;
            if socket
                .send_to(probe.as_bytes(), (Ipv4Addr::new(239, 255, 255, 250), 3702))
                .is_ok()
            {
                socket.set_nonblocking(true)?;
                sockets.push(socket);
            }
        }
    }
    ensure!(
        !sockets.is_empty(),
        "Could not send discovery on an active network interface"
    );
    let stop = Instant::now() + Duration::from_secs(3);
    let mut results = BTreeMap::new();
    let mut data = [0u8; 16384];
    while Instant::now() < stop {
        for socket in &sockets {
            while let Ok((size, peer)) = socket.recv_from(&mut data) {
                if Instant::now() >= stop {
                    break;
                }
                if let Ok(packet) = std::str::from_utf8(&data[..size]) {
                    for result in discovery_matches(packet, &peer.ip().to_string()) {
                        results.insert(result.address.clone(), result);
                    }
                }
            }
        }
        std::thread::sleep(Duration::from_millis(30));
    }
    Ok(results.into_values().collect())
}

fn discovery_matches(xml: &str, peer: &str) -> Vec<Discovery> {
    let Ok(document) = roxmltree::Document::parse(xml) else {
        return Vec::new();
    };
    document
        .descendants()
        .filter(|node| node.has_tag_name("ProbeMatch"))
        .filter_map(|node| {
            let mut endpoint = text(node, "XAddrs")?
                .split_whitespace()
                .filter_map(|uri| Url::parse(uri).ok())
                .find(|url| matches!(url.scheme(), "http" | "https"))?;
            endpoint.set_host(Some(peer)).ok()?;
            let name = text(node, "Scopes")
                .unwrap_or_default()
                .split_whitespace()
                .find_map(|value| value.strip_prefix("onvif://www.onvif.org/name/"))
                .unwrap_or("ONVIF device")
                .replace("%20", " ");
            Some(Discovery {
                address: peer.into(),
                endpoint: endpoint.into(),
                name,
            })
        })
        .collect()
}

pub struct Setup {
    pub mode: Mode,
    pub address: String,
    pub endpoint: String,
    pub name: String,
    pub serial: String,
    pub username: String,
    pub password: String,
    pub channels: u16,
    pub substream: bool,
}

pub fn prepare(input: &Setup) -> Result<Device> {
    let mut serial = input.serial.trim().to_owned();
    let imported_user = input.username.trim().to_owned();
    let mut normalized_address = input.address.trim().to_owned();
    let cameras = match input.mode {
        Mode::Rtsp => {
            let mut uri = Url::parse(&normalized_address).context("Enter the complete RTSP URL")?;
            ensure!(
                matches!(uri.scheme(), "rtsp" | "rtsps") && uri.host().is_some(),
                "Enter an RTSP or RTSPS URL"
            );
            ensure!(
                uri.username().is_empty() && uri.password().is_none(),
                "Use the username and password fields for RTSP credentials"
            );
            uri.set_username("")
                .map_err(|_| anyhow!("Invalid RTSP address"))?;
            uri.set_password(None)
                .map_err(|_| anyhow!("Invalid RTSP address"))?;
            normalized_address = uri.as_str().into();
            vec![Camera {
                name: "Camera 1".into(),
                uri: uri.into(),
                channel: 1,
            }]
        }
        Mode::Dahua | Mode::Onvif => {
            let address = if normalized_address.contains("://") {
                Url::parse(&normalized_address)?
            } else {
                Url::parse(&format!("http://{normalized_address}"))?
            };
            ensure!(
                matches!(address.scheme(), "http" | "https")
                    && address.host().is_some()
                    && address.username().is_empty()
                    && address.password().is_none(),
                "Enter the recorder IP address or HTTP(S) management URL"
            );
            let endpoint = if input.endpoint.is_empty() {
                address.join("/onvif/device_service")?
            } else {
                Url::parse(&input.endpoint)?
            };
            if input.mode == Mode::Dahua {
                let response = dahua_get(
                    address.join("/cgi-bin/magicBox.cgi?action=getSerialNo")?,
                    input,
                )
                .or_else(|_| {
                    onvif_device_serial(&endpoint, input).map(|value| format!("sn={value}"))
                })?;
                if let Some(value) = response
                    .lines()
                    .find_map(|line| line.strip_prefix("sn="))
                    .filter(|value| !value.trim().is_empty())
                {
                    serial = value.trim().into();
                }
                let channels = if input.channels != 0 {
                    input.channels
                } else {
                    let collect = dahua_get(
                        address.join("/cgi-bin/devVideoInput.cgi?action=getCollect")?,
                        input,
                    )
                    .ok()
                    .and_then(|reply| positive_count(&reply, "result="));
                    let remote = dahua_get(address.join("/cgi-bin/magicBox.cgi?action=getProductDefinition&name=MaxRemoteInputChannels")?, input).ok()
                        .and_then(|reply| positive_count(&reply, "table.MaxRemoteInputChannels="));
                    collect.into_iter().chain(remote).max().context(
                        "The recorder did not report its channel count. Set Channels manually.",
                    )?
                };
                (1..=channels.clamp(1, 32))
                    .map(|channel| {
                        let mut uri = address.clone();
                        uri.set_scheme("http")
                            .map_err(|_| anyhow!("Invalid host"))?;
                        let host = uri.host_str().context("Missing host")?;
                        let uri = format!(
                            "rtsp://{host}:554/cam/realmonitor?channel={channel}&subtype={}",
                            u8::from(input.substream)
                        );
                        Ok(Camera {
                            name: format!("Channel {channel:02}"),
                            uri,
                            channel,
                        })
                    })
                    .collect::<Result<Vec<_>>>()?
            } else {
                serial = onvif_device_serial(&endpoint, input)?;
                onvif_cameras(&endpoint, input)?
            }
        }
    };
    Ok(Device {
        id: Uuid::new_v4(),
        name: if input.name.trim().is_empty() {
            "Recorder".into()
        } else {
            input.name.trim().into()
        },
        address: normalized_address,
        serial,
        username: imported_user,
        mode: input.mode,
        cameras,
    })
}

fn http() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout(Duration::from_secs(5))
        .redirects(0)
        .build()
}

fn positive_count(reply: &str, prefix: &str) -> Option<u16> {
    reply
        .lines()
        .find_map(|line| line.strip_prefix(prefix))?
        .trim()
        .parse::<u16>()
        .ok()
        .filter(|count| *count > 0)
}

fn response_text(response: ureq::Response) -> Result<String> {
    let mut value = String::new();
    response
        .into_reader()
        .take(1_048_576)
        .read_to_string(&mut value)?;
    Ok(value)
}

fn dahua_get(url: Url, input: &Setup) -> Result<String> {
    dahua_authenticated(&http(), url, &input.username, &input.password)
}

fn dahua_authenticated(
    agent: &ureq::Agent,
    url: Url,
    username: &str,
    password: &str,
) -> Result<String> {
    let response = match agent.get(url.as_str()).call() {
        Ok(response) => response,
        Err(ureq::Error::Status(401, response)) => {
            let challenge = response
                .header("WWW-Authenticate")
                .context("Recorder did not send an authentication challenge")?;
            let mut digest = digest_auth::parse(challenge)
                .context("Recorder requires an unsupported authentication scheme")?;
            let uri = &url[url::Position::BeforePath..];
            let authorization =
                digest.respond(&digest_auth::AuthContext::new(username, password, uri))?;
            agent
                .get(url.as_str())
                .set("Authorization", &authorization.to_string())
                .call()
                .map_err(|_| anyhow!("Recorder rejected the credentials or did not respond"))?
        }
        Err(_) => bail!("Could not read the recorder identity"),
    };
    response_text(response)
}

#[derive(Clone, Copy)]
pub struct ArchiveRange {
    pub start: chrono::NaiveDateTime,
    pub end: chrono::NaiveDateTime,
}

pub fn dahua_archive_day(
    device: &Device,
    channel: u16,
    day: chrono::NaiveDate,
    password: &str,
) -> Result<Vec<ArchiveRange>> {
    let address = if device.address.contains("://") {
        Url::parse(&device.address)?
    } else {
        Url::parse(&format!("http://{}", device.address))?
    };
    let agent = http();
    let finder = |params: &[(&str, &str)]| {
        let mut uri = address.join("/cgi-bin/mediaFileFind.cgi")?;
        uri.query_pairs_mut().extend_pairs(params.iter().copied());
        // Older Dahua CGI parsers expect an escaped space in recording timestamps.
        if let Some(query) = uri.query().filter(|query| query.contains('+')) {
            uri.set_query(Some(&query.replace('+', "%20")));
        }
        dahua_authenticated(&agent, uri, &device.username, password)
    };
    let created = finder(&[("action", "factory.create")])?;
    let object = created
        .lines()
        .find_map(|line| line.strip_prefix("result="))
        .map(str::trim)
        .filter(|id| id.bytes().all(|byte| byte.is_ascii_digit()) && !id.is_empty())
        .context("Recorder did not provide an archive search handle")?;
    let date = day.format("%Y-%m-%d");
    let start = format!("{date} 00:00:00");
    let end = format!("{date} 23:59:59");
    let result = (|| {
        let response = finder(&[
            ("action", "findFile"),
            ("object", object),
            ("condition.Channel", &channel.to_string()),
            ("condition.StartTime", &start),
            ("condition.EndTime", &end),
        ])?;
        ensure!(
            response.lines().any(|line| line.trim() == "OK"),
            "Recorder rejected the archive search"
        );
        let mut ranges = Vec::new();
        let mut previous_page = None;
        loop {
            let reply = finder(&[
                ("action", "findNextFile"),
                ("object", object),
                ("count", "100"),
            ])?;
            let found = reply
                .lines()
                .find_map(|line| line.strip_prefix("found="))
                .and_then(|value| value.trim().parse::<usize>().ok())
                .context("Unexpected archive search response")?;
            if found == 0 {
                break;
            }
            ensure!(
                previous_page.as_ref() != Some(&reply),
                "Recorder repeated a page of archive results"
            );
            ranges.extend(parse_ranges(&reply));
            previous_page = Some(reply);
        }
        ranges.sort_unstable_by_key(|range| range.start);
        Ok(ranges)
    })();
    let _ = finder(&[("action", "close"), ("object", object)]);
    let _ = finder(&[("action", "destroy"), ("object", object)]);
    result
}

fn parse_ranges(text: &str) -> Vec<ArchiveRange> {
    let mut values = BTreeMap::new();
    for line in text.lines() {
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        let Some((item, field)) = key.split_once("].") else {
            continue;
        };
        let Ok(date) = chrono::NaiveDateTime::parse_from_str(value.trim(), "%Y-%m-%d %H:%M:%S")
        else {
            continue;
        };
        let pair: &mut (Option<_>, Option<_>) = values.entry(item).or_default();
        match field {
            "StartTime" => pair.0 = Some(date),
            "EndTime" => pair.1 = Some(date),
            _ => {}
        }
    }
    values
        .into_values()
        .filter_map(|(start, end)| {
            let (start, end) = (start?, end?);
            (start < end).then_some(ArchiveRange { start, end })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn discovery_uses_the_responders_address() {
        let results = discovery_matches(
            "<ProbeMatches><ProbeMatch><XAddrs>http://192.0.2.9:8080/onvif/device_service</XAddrs><Scopes>onvif://www.onvif.org/name/Store%20NVR</Scopes></ProbeMatch></ProbeMatches>",
            "192.0.2.4",
        );
        assert_eq!(results.len(), 1);
        assert_eq!(
            results[0].endpoint,
            "http://192.0.2.4:8080/onvif/device_service"
        );
        assert_eq!(results[0].name, "Store NVR");
    }

    #[test]
    fn archive_ranges_pair_times_by_record_index() {
        let ranges = parse_ranges(
            "found=2\nitems[0].StartTime=2026-12-05 00:01:00\nitems[1].StartTime=2026-12-05 00:02:00\nitems[0].EndTime=2026-12-05 00:01:30",
        );
        assert_eq!(ranges.len(), 1);
        assert_eq!((ranges[0].end - ranges[0].start).num_seconds(), 30);
    }

    #[test]
    fn onvif_retries_the_soap_post_with_http_digest() -> Result<()> {
        use std::io::{BufRead, BufReader, Write};
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0))?;
        let endpoint = Url::parse(&format!(
            "http://{}/onvif/device_service",
            listener.local_addr()?
        ))?;
        let server = std::thread::spawn(move || -> Result<()> {
            for authorized in [false, true] {
                let (mut socket, _) = listener.accept()?;
                socket.set_read_timeout(Some(Duration::from_secs(3)))?;
                let mut request = BufReader::new(&mut socket);
                let mut first = String::new();
                request.read_line(&mut first)?;
                assert!(first.starts_with("POST /onvif/device_service "));
                let mut headers = String::new();
                loop {
                    let mut line = String::new();
                    if request.read_line(&mut line)? == 0 || line == "\r\n" {
                        break;
                    }
                    headers.push_str(&line);
                }
                let size: usize = headers
                    .lines()
                    .find_map(|line| {
                        let (name, value) = line.split_once(':')?;
                        name.eq_ignore_ascii_case("content-length")
                            .then_some(value.trim().parse().ok())
                            .flatten()
                    })
                    .context("Missing SOAP length")?;
                let mut body = vec![0; size];
                request.read_exact(&mut body)?;
                assert_eq!(body, b"<identity/>");
                let headers = headers.to_ascii_lowercase();
                assert!(headers.contains(
                    "action=\"http://www.onvif.org/ver10/device/wsdl/getdeviceinformation\""
                ));
                assert_eq!(headers.contains("authorization: digest "), authorized);
                if authorized {
                    assert!(headers.contains("uri=\"/onvif/device_service\""));
                    socket.write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\n<ok/>",
                    )?;
                } else {
                    socket.write_all(b"HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Digest realm=\"fixture\", nonce=\"testnonce\", qop=\"auth\", opaque=\"\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
                }
            }
            Ok(())
        });
        let result = onvif_post(
            &endpoint,
            "test-user",
            "test-password",
            "http://www.onvif.org/ver10/device/wsdl/GetDeviceInformation",
            "<identity/>",
            Some("<identity><UsernameToken/></identity>"),
        );
        server.join().expect("ONVIF fixture panicked")?;
        assert_eq!(result?, "<ok/>");
        Ok(())
    }

    #[test]
    #[ignore = "requires a saved LAN recorder at NVR_ONVIF_TEST_HOST"]
    fn onvif_connects_to_saved_recorder() -> Result<()> {
        let host = std::env::var("NVR_ONVIF_TEST_HOST")?;
        let device = Settings::load()?
            .devices
            .into_iter()
            .find(|entry| {
                entry.mode == Mode::Dahua
                    && Url::parse(&format!(
                        "http://{}",
                        entry
                            .address
                            .trim_start_matches("http://")
                            .trim_start_matches("https://")
                    ))
                    .is_ok_and(|url| url.host_str() == Some(host.as_str()))
            })
            .context("No Dahua LAN device is saved for the requested host")?;
        let password = device.password()?;
        let input = Setup {
            mode: Mode::Onvif,
            address: device.address,
            endpoint: String::new(),
            name: device.name,
            serial: String::new(),
            username: device.username,
            password,
            channels: 0,
            substream: true,
        };
        let result = prepare(&input)?;
        assert!(!result.serial.is_empty());
        assert!(!result.cameras.is_empty());
        println!(
            "ONVIF identity and {} playable profile(s) verified",
            result.cameras.len()
        );
        Ok(())
    }

    #[test]
    fn dahua_setup_imports_the_reported_serial_and_channels() -> Result<()> {
        use std::io::{BufRead, BufReader, Write};
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0))?;
        let address = listener.local_addr()?.to_string();
        let server = std::thread::spawn(move || -> Result<()> {
            for (action, body) in [
                ("getSerialNo", "sn=FIXTURE-NVR\r\n"),
                ("getCollect", "result=2\r\n"),
                ("getProductDefinition", "table.MaxRemoteInputChannels=2\r\n"),
            ] {
                let (mut socket, _) = listener.accept()?;
                socket.set_read_timeout(Some(Duration::from_secs(5)))?;
                let mut request = String::new();
                BufReader::new(&socket).read_line(&mut request)?;
                assert!(request.contains(action), "{request}");
                write!(
                    socket,
                    "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}",
                    body.len()
                )?;
            }
            Ok(())
        });
        let result = prepare(&Setup {
            mode: Mode::Dahua,
            address,
            endpoint: String::new(),
            name: "Fixture".into(),
            serial: String::new(),
            username: "operator".into(),
            password: String::new(),
            channels: 0,
            substream: true,
        })?;
        server.join().expect("fixture server panicked")?;
        assert_eq!(result.serial, "FIXTURE-NVR");
        assert_eq!(result.cameras.len(), 2);
        assert!(result.cameras[1].uri.ends_with("channel=2&subtype=1"));
        Ok(())
    }
}

fn text<'a>(node: roxmltree::Node<'a, '_>, name: &str) -> Option<&'a str> {
    node.descendants()
        .find(|child| child.has_tag_name(name))
        .and_then(|child| child.text())
}

fn xml(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

fn soap(endpoint: &Url, input: &Setup, action: &str, body: &str) -> Result<String> {
    let nonce = Uuid::new_v4().into_bytes();
    let time = chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, true);
    let mut digest = Sha1::new();
    digest.update(nonce);
    digest.update(time.as_bytes());
    digest.update(input.password.as_bytes());
    let password = STANDARD.encode(digest.finalize());
    let security = format!(
        r#"<s:Header><w:Security><w:UsernameToken><w:Username>{}</w:Username><w:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">{password}</w:Password><w:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">{}</w:Nonce><u:Created>{time}</u:Created></w:UsernameToken></w:Security></s:Header>"#,
        xml(&input.username),
        STANDARD.encode(nonce)
    );
    let envelope = |header: &str| {
        format!(
            r#"<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:d="http://www.onvif.org/ver10/device/wsdl" xmlns:m="http://www.onvif.org/ver10/media/wsdl" xmlns:t="http://www.onvif.org/ver10/schema" xmlns:w="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" xmlns:u="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">{header}<s:Body>{body}</s:Body></s:Envelope>"#
        )
    };
    let operation = action.rsplit('/').next().unwrap_or(action);
    onvif_post(
        endpoint,
        &input.username,
        &input.password,
        action,
        &envelope(""),
        Some(&envelope(&security)),
    )
    .map_err(|error| anyhow!("ONVIF {operation}: {error}"))
}

fn onvif_post(
    endpoint: &Url,
    username: &str,
    password: &str,
    action: &str,
    message: &str,
    legacy_message: Option<&str>,
) -> Result<String> {
    let agent = http();
    let content_type = format!(r#"application/soap+xml; charset=utf-8; action="{action}""#);
    let request = || {
        agent
            .post(endpoint.as_str())
            .set("Content-Type", &content_type)
    };
    let result = match request().send_string(message) {
        Err(ureq::Error::Status(401, response)) => {
            let header = response.all("WWW-Authenticate");
            let mut challenge = header
                .into_iter()
                .find_map(|value| digest_auth::parse(value).ok())
                .context("ONVIF requires an authentication method this viewer does not support")?;
            let target = &endpoint[url::Position::BeforePath..url::Position::AfterQuery];
            let credentials = digest_auth::AuthContext::new_post(
                username,
                password,
                target,
                Some(message.as_bytes()),
            );
            let authorization = challenge.respond(&credentials)?;
            request()
                .set("Authorization", &authorization.to_string())
                .send_string(message)
        }
        Ok(response) | Err(ureq::Error::Status(400 | 500, response)) => {
            let status = response.status();
            let payload = response_text(response)?;
            match (onvif_fault(&payload), legacy_message) {
                (Some(_), Some(legacy)) if is_onvif_auth_fault(&payload) => {
                    request().send_string(legacy)
                }
                (Some(error), _) => bail!("{error}"),
                (None, _) if status < 400 => return Ok(payload),
                (None, _) => bail!("The recorder returned HTTP {status} for the ONVIF request"),
            }
        }
        other => other,
    };
    let response = match result {
        Ok(response) => response,
        Err(ureq::Error::Status(401 | 403, _)) => {
            bail!("The recorder rejected ONVIF access. Check the ONVIF account and permissions.")
        }
        Err(ureq::Error::Status(404, _)) => bail!(
            "The recorder could not find its ONVIF service. Check the port and service settings."
        ),
        Err(ureq::Error::Status(status, response)) => {
            let payload = response_text(response)?;
            if let Some(error) = onvif_fault(&payload) {
                bail!("{error}");
            }
            bail!("The recorder returned HTTP {status} for the ONVIF request");
        }
        Err(ureq::Error::Transport(_)) => bail!(
            "Could not connect to the ONVIF service. Check its address, port, and HTTPS settings."
        ),
    };
    let payload = response_text(response)?;
    if let Some(error) = onvif_fault(&payload) {
        bail!("{error}");
    }
    Ok(payload)
}

fn is_onvif_auth_fault(payload: &str) -> bool {
    [
        "NotAuthorized",
        "FailedAuthentication",
        "MessageExpired",
        "InvalidSecurityTimestamp",
    ]
    .iter()
    .any(|code| payload.contains(code))
}

fn onvif_fault(payload: &str) -> Option<&'static str> {
    let document = roxmltree::Document::parse(payload).ok()?;
    let fault = document
        .descendants()
        .find(|node| node.has_tag_name("Fault"))?;
    let values = fault
        .descendants()
        .filter_map(|node| node.text())
        .collect::<String>();
    if values.contains("MessageExpired") || values.contains("InvalidSecurityTimestamp") {
        Some("The recorder rejected the ONVIF timestamp. Check its date, time, and time zone.")
    } else if values.contains("NotAuthorized") || values.contains("FailedAuthentication") {
        Some(
            "ONVIF sign-in was rejected. Check the ONVIF account, permissions, and recorder clock.",
        )
    } else {
        Some("The recorder returned an ONVIF service fault")
    }
}

fn onvif_device_serial(endpoint: &Url, input: &Setup) -> Result<String> {
    let result = soap(
        endpoint,
        input,
        "http://www.onvif.org/ver10/device/wsdl/GetDeviceInformation",
        "<d:GetDeviceInformation/>",
    )?;
    let doc = roxmltree::Document::parse(&result)?;
    Ok(text(doc.root(), "SerialNumber")
        .context("Recorder did not report a serial number")?
        .into())
}

fn onvif_cameras(endpoint: &Url, input: &Setup) -> Result<Vec<Camera>> {
    let result = soap(
        endpoint,
        input,
        "http://www.onvif.org/ver10/device/wsdl/GetCapabilities",
        "<d:GetCapabilities><d:Category>Media</d:Category></d:GetCapabilities>",
    )?;
    let doc = roxmltree::Document::parse(&result)?;
    let media = doc
        .descendants()
        .find(|node| node.has_tag_name("Media"))
        .and_then(|node| text(node, "XAddr"))
        .context("Recorder did not advertise an ONVIF Media endpoint")?;
    let mut media = Url::parse(media)?;
    media.set_host(endpoint.host_str())?;
    ensure!(
        matches!(media.scheme(), "http" | "https"),
        "Unexpected ONVIF Media endpoint"
    );
    let result = soap(
        &media,
        input,
        "http://www.onvif.org/ver10/media/wsdl/GetProfiles",
        "<m:GetProfiles/>",
    )?;
    let doc = roxmltree::Document::parse(&result)?;
    let mut cameras = Vec::new();
    let mut sources = std::collections::HashSet::new();
    for profile in doc
        .descendants()
        .filter(|node| node.has_tag_name("Profiles"))
        .take(64)
    {
        let Some(token) = profile.attribute("token") else {
            continue;
        };
        let source = text(profile, "SourceToken").unwrap_or(token);
        if sources.contains(source) {
            continue;
        }
        let request = format!(
            "<m:GetStreamUri><m:StreamSetup><t:Stream>RTP-Unicast</t:Stream><t:Transport><t:Protocol>RTSP</t:Protocol></t:Transport></m:StreamSetup><m:ProfileToken>{}</m:ProfileToken></m:GetStreamUri>",
            xml(token)
        );
        let Ok(response) = soap(
            &media,
            input,
            "http://www.onvif.org/ver10/media/wsdl/GetStreamUri",
            &request,
        ) else {
            continue;
        };
        let response = roxmltree::Document::parse(&response)?;
        let Some(uri) = text(response.root(), "Uri") else {
            continue;
        };
        let mut uri = authenticated_uri(uri, "", "")?;
        uri.set_host(endpoint.host_str())?;
        sources.insert(source);
        let channel = cameras.len() as u16 + 1;
        cameras.push(Camera {
            name: text(profile, "Name").unwrap_or("Camera").into(),
            uri: uri.into(),
            channel,
        });
        if cameras.len() >= 32 {
            break;
        }
    }
    ensure!(
        !cameras.is_empty(),
        "The recorder did not return a playable ONVIF media profile"
    );
    Ok(cameras)
}
