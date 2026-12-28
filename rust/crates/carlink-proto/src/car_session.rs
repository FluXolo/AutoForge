//! Car session orchestrator, screen state, video pull/push queuing, and watchdog policies (`CarSession.kt`).

use std::collections::VecDeque;
use std::io::{Read, Write};
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr, TcpListener};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, Instant};

use serde_json::Value;

use crate::adb::AdbTransport;
use crate::mirror::{
    CaptureConfig, MirrorControlChannel, MirrorDataChannel, MirrorHost, MirrorStream,
    StreamHandler, StreamRouter, TouchPoint, KEYCODE_BACK, KEYCODE_MEDIA_NEXT,
    KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_MEDIA_PREVIOUS, KEYCODE_VOICE_ASSIST,
};
use crate::pxc::{ClientInfoDevice, PxcChannel};
use crate::qd::{PhoneDisplayInfo, QdTransport};
use crate::qd_wifi::QdWifiTransport;
use crate::socket_transport::{CarTransport, SocketTransport};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum CarScreen {
    Waiting = 0,
    Starting = 1,
    NotResponding = 2,
    Closed = 3,
}

impl CarScreen {
    pub fn from_i32(v: i32) -> Option<Self> {
        match v {
            0 => Some(Self::Waiting),
            1 => Some(Self::Starting),
            2 => Some(Self::NotResponding),
            3 => Some(Self::Closed),
            _ => None,
        }
    }
}

pub struct CarScreenInfo;

static SCREEN_IS_PORTRAIT: Mutex<Option<bool>> = Mutex::new(None);
static SCREEN_WIDTH: AtomicI32 = AtomicI32::new(0);
static SCREEN_HEIGHT: AtomicI32 = AtomicI32::new(0);
static SCREEN_FPS: AtomicI32 = AtomicI32::new(0);

impl CarScreenInfo {
    pub fn update(width: i32, height: i32) {
        if width <= 0 || height <= 0 {
            return;
        }
        SCREEN_WIDTH.store(width, Ordering::SeqCst);
        SCREEN_HEIGHT.store(height, Ordering::SeqCst);
        *SCREEN_IS_PORTRAIT.lock().unwrap_or_else(|e| e.into_inner()) = Some(height > width);
    }

    pub fn update_fps(fps: i32) {
        if fps > 0 {
            SCREEN_FPS.store(fps, Ordering::SeqCst);
        }
    }

    pub fn fps() -> i32 {
        SCREEN_FPS.load(Ordering::SeqCst)
    }

    pub fn is_portrait() -> Option<bool> {
        *SCREEN_IS_PORTRAIT.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn width() -> i32 {
        SCREEN_WIDTH.load(Ordering::SeqCst)
    }

    pub fn height() -> i32 {
        SCREEN_HEIGHT.load(Ordering::SeqCst)
    }
}

/// Pure policy: automatic reopens must not undo an unplug or a deliberate exit.
pub fn may_auto_open_aa(released: bool, screen: CarScreen) -> bool {
    !released && screen != CarScreen::Closed
}

/// Pure policy: a still screen is fine while AA answers pings; 90s video silence is a freeze.
pub fn aa_stalled(silent_ms: i64, video_stale_ms: i64, silent_limit_ms: i64) -> bool {
    silent_ms > silent_limit_ms || video_stale_ms > 90_000
}

/// Pure policy: reconnect backoff >= 30s means AA's server is gone.
pub fn lost_server(connection_active: bool, inactive_for_ms: i64) -> bool {
    !connection_active && inactive_for_ms >= 30_000
}

/// Probes whether a local TCP server is listening on `port` (IPv4 or IPv6) without connecting to it.
pub fn is_listening(port: u16) -> bool {
    let addrs = [
        SocketAddr::from((Ipv4Addr::LOCALHOST, port)),
        SocketAddr::from((Ipv4Addr::UNSPECIFIED, port)),
        SocketAddr::from((Ipv6Addr::LOCALHOST, port)),
        SocketAddr::from((Ipv6Addr::UNSPECIFIED, port)),
    ];
    for addr in addrs {
        match TcpListener::bind(addr) {
            Ok(l) => {
                drop(l);
            }
            Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => return true,
            Err(e) if e.kind() == std::io::ErrorKind::AddrNotAvailable => continue,
            Err(_) => continue,
        }
    }
    false
}

#[derive(Debug, Clone)]
pub struct DeviceInfo {
    pub brand: String,
    pub model: String,
    pub os_version: String,
    pub sdk_int: i32,
    pub display_width_px: i32,
    pub display_height_px: i32,
}

impl Default for DeviceInfo {
    fn default() -> Self {
        Self {
            brand: "Android".to_string(),
            model: "Android".to_string(),
            os_version: "14".to_string(),
            sdk_int: 34,
            display_width_px: 1080,
            display_height_px: 2400,
        }
    }
}

pub trait CarSessionCallbacks: Send + Sync + 'static {
    fn log(&self, line: &str);
    fn log_bytes(&self, dir: &str, bytes: &[u8]);
    fn verbose_logging(&self) -> bool;
    fn hex_preview(&self, data: &[u8]) -> String;
    fn video_bitrate_kbps(&self) -> i32;
    fn video_fps_preference(&self) -> i32 {
        0
    }
    fn adaptive_bitrate_enabled(&self) -> bool {
        true
    }
    fn query_gps_json(&self) -> Vec<u8>;
    fn check_network_json(&self) -> Vec<u8>;
    fn on_client_info(
        &self,
        car_brand: Option<String>,
        car_model: Option<String>,
        car_id: Option<String>,
    );
    fn on_configure_encoder(&self, width: i32, height: i32, fps: i32, bit_rate: i32);
    fn on_update_bitrate(&self, _bit_rate_bps: i32) {}
    fn on_request_key_frame(&self);
    fn on_display_touch(&self, action: i32, x: f32, y: f32);
    fn on_display_multi_touch(&self, ids: &[i32], actions: &[i32], xs: &[f32], ys: &[f32]) {
        if let (Some(&act), Some(&x), Some(&y)) = (actions.first(), xs.first(), ys.first()) {
            let _ = ids;
            self.on_display_touch(act, x, y);
        }
    }
    fn on_display_redraw(&self);
    fn on_car_key(&self, _android_keycode: i32) {}
    fn on_close_aa(&self);
    fn on_streaming(&self);
    fn on_transport_closed(&self, reason: &str);
    fn on_mirror_frame_stats(&self, size: usize);
    fn on_mirror_frame_dropped(&self, count: u64);
}

#[derive(Debug, Clone)]
pub struct AdaptiveBitrate {
    base_bps: i32,
    current_bps: i32,
    min_bps: i32,
    last_adjust_at: Instant,
    clean_since: Instant,
    congestion_hits: u32,
    last_hit_at: Instant,
}

impl AdaptiveBitrate {
    pub fn new(base_bps: i32, now: Instant) -> Self {
        let clamped = base_bps.max(1_000_000);
        Self {
            base_bps: clamped,
            current_bps: clamped,
            min_bps: 2_500_000.min(clamped),
            last_adjust_at: now - Duration::from_secs(10),
            clean_since: now,
            congestion_hits: 0,
            last_hit_at: now - Duration::from_secs(10),
        }
    }

    pub fn current_bps(&self) -> i32 {
        self.current_bps
    }

    pub fn on_congestion(&mut self, now: Instant) -> Option<i32> {
        self.on_congestion_with_threshold(now, 1)
    }

    pub fn on_congestion_with_threshold(
        &mut self,
        now: Instant,
        required_hits: u32,
    ) -> Option<i32> {
        self.clean_since = now;
        if now.duration_since(self.last_hit_at) > Duration::from_secs(3) {
            self.congestion_hits = 1;
        } else {
            self.congestion_hits = self.congestion_hits.saturating_add(1);
        }
        self.last_hit_at = now;
        if self.congestion_hits < required_hits.max(1) {
            return None;
        }
        if now.duration_since(self.last_adjust_at) < Duration::from_secs(2) {
            return None;
        }
        self.congestion_hits = 0;
        let next = ((self.current_bps as i64 * 3) / 4) as i32;
        let clamped = next.max(self.min_bps);
        self.last_adjust_at = now;
        if clamped < self.current_bps {
            self.current_bps = clamped;
            Some(clamped)
        } else {
            None
        }
    }

    pub fn on_healthy(&mut self, now: Instant) -> Option<i32> {
        if self.current_bps >= self.base_bps {
            return None;
        }
        if now.duration_since(self.clean_since) < Duration::from_secs(5)
            || now.duration_since(self.last_adjust_at) < Duration::from_secs(3)
        {
            return None;
        }
        let step = ((self.current_bps as i64 * 15) / 100).max(250_000) as i32;
        let next = (self.current_bps + step).min(self.base_bps);
        self.last_adjust_at = now;
        if next > self.current_bps {
            self.current_bps = next;
            Some(next)
        } else {
            None
        }
    }
}

pub fn parse_pxc_client_info(info: &Value) -> (Option<String>, Option<String>, Option<String>) {
    let pick = |keys: &[&str]| -> Option<String> {
        keys.iter().find_map(|k| {
            info.get(*k)
                .and_then(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
        })
    };
    let brand = pick(&["carBrand", "brand"]);
    let model = pick(&[
        "carModel",
        "carName",
        "carType",
        "deviceName",
        "huModel",
        "model",
    ]);
    let clean_model = match (&brand, model) {
        (Some(b), Some(m)) => {
            if m.to_lowercase().starts_with(&b.to_lowercase()) {
                Some(m)
            } else {
                Some(format!("{b} {m}"))
            }
        }
        (None, Some(m)) => Some(m),
        (Some(b), None) => Some(b.clone()),
        (None, None) => None,
    };
    let car_id = pick(&["carUUID", "carId", "deviceId", "uuid"]).or_else(|| clean_model.clone());
    (brand, clean_model, car_id)
}

struct FrameState {
    config: Option<CaptureConfig>,
    last_bit_rate: i32,
    adaptive: AdaptiveBitrate,
    encoder_active: bool,
    encoder_w: i32,
    encoder_h: i32,
    data_stream: Option<Arc<dyn MirrorStream>>,
    codec_config: Option<Vec<u8>>,
    config_sent: bool,
    pull_queue: VecDeque<Vec<u8>>,
    frames_sent: u64,
    frames_encoded: u64,
    frame_requests: u64,
    pending_requests: usize,
    waiting_for_key: bool,
    last_key_req_at: Instant,
}

impl FrameState {
    /// Rate-limits encoder sync-frame requests to at most once every 1.5 s so a brief
    /// USB/Wi-Fi hiccup never triggers back-to-back 150 KB IDR storms that lock up car decoders.
    fn try_mark_key_req(&mut self, now: Instant) -> bool {
        if now.duration_since(self.last_key_req_at) >= Duration::from_millis(1_500) {
            self.last_key_req_at = now;
            true
        } else {
            false
        }
    }
}

pub struct CarSession {
    self_weak: Weak<CarSession>,
    callbacks: Arc<dyn CarSessionCallbacks>,
    device: DeviceInfo,
    released: AtomicBool,
    is_cable: AtomicBool,
    encoder_active: AtomicBool,
    frame_state: Mutex<FrameState>,
    transport: Mutex<Option<Arc<dyn CarTransport>>>,
    pxc: Mutex<Option<Arc<PxcChannel>>>,
    socket_transport: Mutex<Option<Arc<SocketTransport>>>,
    adb_transport: Mutex<Option<Arc<AdbTransport>>>,
}

impl CarSession {
    const MAX_PULL_QUEUE: usize = 1;
    const ENCODER_STALL_MS: u64 = 200;
    const MAX_PUSH_LAG_WIRELESS_MS: i64 = 80;
    const MAX_PUSH_LAG_CABLE_MS: i64 = 250;

    pub fn new(device: DeviceInfo, callbacks: Arc<dyn CarSessionCallbacks>) -> Arc<Self> {
        let now = Instant::now();
        Arc::new_cyclic(|weak| Self {
            self_weak: weak.clone(),
            callbacks,
            device,
            released: AtomicBool::new(false),
            is_cable: AtomicBool::new(false),
            encoder_active: AtomicBool::new(false),
            frame_state: Mutex::new(FrameState {
                config: None,
                last_bit_rate: -1,
                adaptive: AdaptiveBitrate::new(8_000_000, now),
                encoder_active: false,
                encoder_w: 0,
                encoder_h: 0,
                data_stream: None,
                codec_config: None,
                config_sent: false,
                pull_queue: VecDeque::new(),
                frames_sent: 0,
                frames_encoded: 0,
                frame_requests: 0,
                pending_requests: 0,
                waiting_for_key: true,
                last_key_req_at: now - Duration::from_secs(10),
            }),
            transport: Mutex::new(None),
            pxc: Mutex::new(None),
            socket_transport: Mutex::new(None),
            adb_transport: Mutex::new(None),
        })
    }

    pub fn start_cable(
        self: &Arc<Self>,
        is_qd: bool,
        reader: Box<dyn Read + Send>,
        writer: Box<dyn Write + Send>,
    ) {
        self.start_cable_with_close_hook(is_qd, reader, writer, Box::new(|| {}));
    }

    pub fn start_cable_with_close_hook(
        self: &Arc<Self>,
        is_qd: bool,
        reader: Box<dyn Read + Send>,
        writer: Box<dyn Write + Send>,
        close_io: Box<dyn FnOnce() + Send>,
    ) {
        self.is_cable.store(true, Ordering::SeqCst);
        let me = Arc::clone(self);
        if is_qd {
            let display = PhoneDisplayInfo {
                width_px: self.device.display_width_px,
                height_px: self.device.display_height_px,
                sdk_int: self.device.sdk_int,
                manufacturer: self.device.brand.clone(),
                model: self.device.model.clone(),
            };
            let cb_log = Arc::clone(&self.callbacks);
            let cb_bytes = Arc::clone(&self.callbacks);
            let qd = QdTransport::new(
                Some(reader),
                Some(writer),
                display,
                Arc::clone(self) as Arc<dyn MirrorHost>,
                Arc::new(move |line| cb_log.log(line)),
                Arc::new(move |dir, b| cb_bytes.log_bytes(dir, b)),
                Box::new(move |reason| me.on_transport_closed(reason)),
            );
            qd.set_close_io_hook(close_io);
            qd.start();
            *self.transport.lock().unwrap_or_else(|e| e.into_inner()) = Some(qd);
        } else {
            let adb = AdbTransport::new(
                reader,
                writer,
                Box::new({
                    let cb = Arc::clone(&self.callbacks);
                    move |line| cb.log(line)
                }),
                self.build_channel_router(),
                Box::new(move |reason| me.on_transport_closed(reason)),
            );
            adb.set_close_io_hook(close_io);
            *self.adb_transport.lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::clone(&adb));
            adb.start();
            *self.transport.lock().unwrap_or_else(|e| e.into_inner()) = Some(adb);
        }
    }

    pub fn start_wireless(self: &Arc<Self>) -> Arc<SocketTransport> {
        self.is_cable.store(false, Ordering::SeqCst);
        let me = Arc::clone(self);
        let cb_log = Arc::clone(&self.callbacks);
        let cb_bytes = Arc::clone(&self.callbacks);
        let sock = SocketTransport::new(
            Arc::new(move |line| cb_log.log(line)),
            Arc::new(move |dir, b| cb_bytes.log_bytes(dir, b)),
            self.build_channel_router(),
            Box::new(move |reason| me.on_transport_closed(reason)),
        );
        *self
            .socket_transport
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = Some(Arc::clone(&sock));
        sock.start();
        *self.transport.lock().unwrap_or_else(|e| e.into_inner()) =
            Some(Arc::clone(&sock) as Arc<dyn CarTransport>);
        sock
    }

    pub fn start_wireless_qd(self: &Arc<Self>) -> Arc<QdWifiTransport> {
        self.is_cable.store(false, Ordering::SeqCst);
        let display = PhoneDisplayInfo {
            width_px: self.device.display_width_px,
            height_px: self.device.display_height_px,
            sdk_int: self.device.sdk_int,
            manufacturer: self.device.brand.clone(),
            model: self.device.model.clone(),
        };
        let me = Arc::clone(self);
        let cb_log = Arc::clone(&self.callbacks);
        let cb_bytes = Arc::clone(&self.callbacks);
        let qd_wifi = QdWifiTransport::new(
            display,
            Arc::clone(self) as Arc<dyn MirrorHost>,
            Arc::new(move |line| cb_log.log(line)),
            Arc::new(move |dir, b| cb_bytes.log_bytes(dir, b)),
            Box::new(move |reason| me.on_transport_closed(reason)),
        );
        qd_wifi.start();
        *self.transport.lock().unwrap_or_else(|e| e.into_inner()) =
            Some(Arc::clone(&qd_wifi) as Arc<dyn CarTransport>);
        qd_wifi
    }

    fn build_channel_router(self: &Arc<Self>) -> StreamRouter {
        let me_for_lookup_pxc = Arc::downgrade(self);
        let cb_pxc_log = Arc::clone(&self.callbacks);
        let cb_pxc_info = Arc::clone(&self.callbacks);
        let cb_pxc_reply = Arc::clone(&self.callbacks);
        let pxc = Arc::new(PxcChannel::new(
            ClientInfoDevice {
                phone_brand: self.device.brand.clone(),
                phone_model: self.device.model.clone(),
                phone_os_version: self.device.os_version.clone(),
            },
            Box::new(move |id| {
                me_for_lookup_pxc
                    .upgrade()
                    .and_then(|s| s.lookup_stream(id))
            }),
            Box::new(move |line| cb_pxc_log.log(line)),
            Box::new(move |info: &Value| {
                let (brand, model, id) = parse_pxc_client_info(info);
                cb_pxc_info.on_client_info(brand, model, id);
            }),
            Box::new(move |cmd| match cmd {
                0x10430 => Some(cb_pxc_reply.query_gps_json()),
                0x10750 => Some(cb_pxc_reply.check_network_json()),
                _ => None,
            }),
        ));
        *self.pxc.lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::clone(&pxc));

        let cb_ctrl_log = Arc::clone(&self.callbacks);
        let cb_ctrl_verb = Arc::clone(&self.callbacks);
        let cb_ctrl_hex = Arc::clone(&self.callbacks);
        let ctrl = Arc::new(MirrorControlChannel::new(
            Arc::clone(self),
            Box::new(move |line| cb_ctrl_log.log(line)),
            Box::new(move || cb_ctrl_verb.verbose_logging()),
            Box::new(move |b| cb_ctrl_hex.hex_preview(b)),
        ));

        let me_for_lookup_data = Arc::downgrade(self);
        let cb_data_log = Arc::clone(&self.callbacks);
        let data = Arc::new(MirrorDataChannel::new(
            Arc::clone(self),
            Box::new(move |line| cb_data_log.log(line)),
            Box::new(move |id| {
                me_for_lookup_data
                    .upgrade()
                    .and_then(|s| s.lookup_stream(id))
            }),
        ));

        Box::new(move |service| match service {
            "tcp:10922" => Some(Arc::clone(&pxc) as Arc<dyn StreamHandler>),
            "tcp:10921" => Some(Arc::clone(&ctrl) as Arc<dyn StreamHandler>),
            "tcp:10920" => Some(Arc::clone(&data) as Arc<dyn StreamHandler>),
            _ => None,
        })
    }

    fn lookup_stream(&self, local_id: i32) -> Option<Arc<dyn MirrorStream>> {
        if let Some(adb) = self
            .adb_transport
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            if let Some(s) = adb.lookup_stream(local_id) {
                return Some(s);
            }
        }
        if let Some(sock) = self
            .socket_transport
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            if let Some(s) = sock.lookup_stream(local_id) {
                return Some(s);
            }
        }
        None
    }

    pub fn stop(&self) {
        let t = self
            .transport
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        if let Some(t) = t {
            t.stop("stopped by user");
        } else {
            self.release();
        }
    }

    fn on_transport_closed(&self, reason: &str) {
        self.release();
        self.callbacks.on_transport_closed(reason);
    }

    pub fn release(&self) {
        self.released.store(true, Ordering::SeqCst);
        self.encoder_active.store(false, Ordering::SeqCst);
        let mut fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
        fs.data_stream = None;
        fs.pull_queue.clear();
        fs.encoder_active = false;
    }

    pub fn is_released(&self) -> bool {
        self.released.load(Ordering::SeqCst)
    }

    pub fn stats_snapshot(&self) -> (u64, u64, u64, usize, usize) {
        let fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
        (
            fs.frame_requests,
            fs.frames_sent,
            fs.frames_encoded,
            fs.pull_queue.len(),
            fs.pending_requests,
        )
    }

    pub fn mark_encoder_ready(&self, ready: bool) {
        self.encoder_active.store(ready, Ordering::SeqCst);
        self.frame_state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .encoder_active = ready;
    }

    pub fn on_encoded_frame(&self, data: &[u8], is_config: bool, is_key: bool) {
        if !is_config {
            self.callbacks.on_mirror_frame_stats(data.len());
        }
        let mut request_key = false;
        let mut dropped_count = 0u64;
        let mut new_bitrate: Option<i32> = None;
        let mut enc_log: Option<String> = None;
        let mut send_log: Option<String> = None;
        let mut clear_backlog_stream: Option<Arc<dyn MirrorStream>> = None;
        let mut write_action: Option<(Arc<dyn MirrorStream>, Vec<u8>)> = None;
        let adaptive_on = self.callbacks.adaptive_bitrate_enabled();
        let is_cable = self.is_cable.load(Ordering::SeqCst);
        let cable_hits = if is_cable { 2 } else { 1 };
        let max_push_lag_ms = if is_cable {
            Self::MAX_PUSH_LAG_CABLE_MS
        } else {
            Self::MAX_PUSH_LAG_WIRELESS_MS
        };
        let now = Instant::now();
        {
            let mut fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            fs.frames_encoded += 1;
            if fs.frames_encoded <= 2 {
                enc_log = Some(format!(
                    "encoder output #{} config={is_config} key={is_key} {} bytes",
                    fs.frames_encoded,
                    data.len()
                ));
            }
            let pull = fs.config.as_ref().is_none_or(|c| c.want_fps == 0);
            if is_config {
                fs.codec_config = Some(data.to_vec());
                fs.config_sent = false;
            } else if let Some(stream) = fs.data_stream.clone() {
                if fs.waiting_for_key && !is_key {
                    dropped_count = 1;
                    request_key = fs.try_mark_key_req(now);
                } else {
                    if fs.waiting_for_key {
                        fs.waiting_for_key = false;
                    }
                    if pull {
                        if fs.pending_requests > 0 {
                            fs.pending_requests -= 1;
                            let (wire, slog) = Self::prepare_frame_locked(&mut fs, data);
                            write_action = Some((stream, wire));
                            send_log = slog;
                            if adaptive_on {
                                new_bitrate = fs.adaptive.on_healthy(now);
                            }
                        } else if fs.pull_queue.len() >= Self::MAX_PULL_QUEUE {
                            if !is_key {
                                fs.waiting_for_key = true;
                                request_key = fs.try_mark_key_req(now);
                            } else {
                                dropped_count = fs.pull_queue.len() as u64;
                                fs.pull_queue.clear();
                                fs.pull_queue.push_back(data.to_vec());
                            }
                            if adaptive_on {
                                new_bitrate =
                                    fs.adaptive.on_congestion_with_threshold(now, cable_hits);
                            }
                        } else {
                            fs.pull_queue.push_back(data.to_vec());
                        }
                    } else if stream.backlog_age_ms() > max_push_lag_ms {
                        if !is_key {
                            fs.waiting_for_key = true;
                            request_key = fs.try_mark_key_req(now);
                        } else {
                            clear_backlog_stream = Some(Arc::clone(&stream));
                            let (wire, slog) = Self::prepare_frame_locked(&mut fs, data);
                            write_action = Some((stream, wire));
                            send_log = slog;
                        }
                        if adaptive_on {
                            new_bitrate = fs.adaptive.on_congestion_with_threshold(now, cable_hits);
                        }
                    } else {
                        let (wire, slog) = Self::prepare_frame_locked(&mut fs, data);
                        write_action = Some((stream, wire));
                        send_log = slog;
                        if adaptive_on {
                            new_bitrate = fs.adaptive.on_healthy(now);
                        }
                    }
                }
            }
        }
        // Perform all transport I/O and callbacks strictly OUTSIDE `self.frame_state` so
        // re-entrant `MirrorHost` callbacks (e.g. `on_start_video` on backpressure) can never deadlock.
        if let Some(line) = enc_log {
            self.callbacks.log(&line);
        }
        if let Some(stream) = clear_backlog_stream {
            stream.clear_backlog();
        }
        if let Some((stream, wire)) = write_action {
            stream.write(&wire);
        }
        if let Some(line) = send_log {
            self.callbacks.log(&line);
        }
        if let Some(bps) = new_bitrate {
            self.callbacks
                .log(&format!("adaptive bitrate -> {} kbps", bps / 1000));
            self.callbacks.on_update_bitrate(bps);
        }
        if dropped_count > 0 {
            self.callbacks.on_mirror_frame_dropped(dropped_count);
        }
        if request_key {
            self.callbacks.on_request_key_frame();
        }
    }

    fn prepare_frame_locked(fs: &mut FrameState, frame: &[u8]) -> (Vec<u8>, Option<String>) {
        let wire = if !fs.config_sent {
            if let Some(ref cfg) = fs.codec_config {
                let mut combined = MirrorDataChannel::<Self>::frame(cfg);
                combined.extend_from_slice(&MirrorDataChannel::<Self>::frame(frame));
                fs.config_sent = true;
                combined
            } else {
                MirrorDataChannel::<Self>::frame(frame)
            }
        } else {
            MirrorDataChannel::<Self>::frame(frame)
        };
        fs.frames_sent += 1;
        let log_line = if fs.frames_sent <= 3 || fs.frames_sent.is_multiple_of(300) {
            Some(format!(
                "frame sent #{} ({} bytes)",
                fs.frames_sent,
                frame.len()
            ))
        } else {
            None
        };
        (wire, log_line)
    }

    fn schedule_starvation_check(&self, stream: Arc<dyn MirrorStream>, sent_before: u64) {
        let weak = self.self_weak.clone();
        let _ = std::thread::Builder::new()
            .name("CarSession-stall".to_string())
            .spawn(move || {
                std::thread::sleep(Duration::from_millis(CarSession::ENCODER_STALL_MS));
                let Some(sess) = weak.upgrade() else {
                    return;
                };
                let mut redraw = false;
                {
                    let mut fs = sess.frame_state.lock().unwrap_or_else(|e| e.into_inner());
                    let same_stream = fs
                        .data_stream
                        .as_ref()
                        .is_some_and(|s| s.local_id() == stream.local_id());
                    if fs.frames_sent == sent_before && fs.pending_requests > 0 && same_stream {
                        fs.pending_requests -= 1;
                        redraw = true;
                    }
                }
                if redraw {
                    stream.write(&MirrorDataChannel::<CarSession>::NO_FRAME);
                    sess.callbacks.on_display_redraw();
                }
            });
    }
}

impl MirrorHost for CarSession {
    fn on_capture_config(&self, config: CaptureConfig) {
        CarScreenInfo::update(config.width, config.height);
        CarScreenInfo::update_fps(config.want_fps);
        let pref_fps = self.callbacks.video_fps_preference();
        let fps = if pref_fps > 0 {
            pref_fps
        } else if config.want_fps > 0 {
            config.want_fps
        } else {
            30
        };
        let user_br = self.callbacks.video_bitrate_kbps().max(0) * 1000;
        let bit_rate = if user_br > 0 {
            user_br
        } else if config.bit_rate > 0 {
            // Exact car-matched auto bitrate clamped to a safe range (e.g., Geely Emgrand
            // requests 3_801_600 bps -> kept at 3_801_600 bps) so embedded car decoders never choke.
            config.bit_rate.clamp(3_000_000, 6_000_000)
        } else {
            6_000_000
        };
        let ew = config.encode_width();
        let eh = config.encode_height();
        let unchanged = {
            let mut fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            if fs.encoder_active
                && fs.config.as_ref() == Some(&config)
                && bit_rate == fs.last_bit_rate
            {
                true
            } else {
                fs.config = Some(config);
                fs.last_bit_rate = bit_rate;
                fs.adaptive = AdaptiveBitrate::new(bit_rate, Instant::now());
                fs.encoder_w = ew;
                fs.encoder_h = eh;
                fs.codec_config = None;
                fs.config_sent = false;
                fs.pull_queue.clear();
                false
            }
        };
        if unchanged {
            self.callbacks
                .log("CONFIG_CAPTURE repeated with no change -- not rebuilding encoder");
            return;
        }
        self.callbacks.on_configure_encoder(ew, eh, fps, bit_rate);
    }

    fn on_start_video(&self) -> bool {
        self.callbacks.on_request_key_frame();
        self.encoder_active.load(Ordering::SeqCst)
    }

    fn on_touch(&self, action: i32, x: i32, y: i32) {
        let (fx, fy) = {
            let fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            let Some(ref c) = fs.config else {
                return;
            };
            if !fs.encoder_active || c.width <= 0 || c.height <= 0 {
                return;
            }
            (
                x as f32 * fs.encoder_w as f32 / c.width as f32,
                y as f32 * fs.encoder_h as f32 / c.height as f32,
            )
        };
        self.callbacks.on_display_touch(action, fx, fy);
    }

    fn on_multi_touch(&self, points: &[TouchPoint]) {
        let (ids, actions, xs, ys) = {
            let fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            let Some(ref c) = fs.config else {
                return;
            };
            if !fs.encoder_active || c.width <= 0 || c.height <= 0 {
                return;
            }
            let sx = fs.encoder_w as f32 / c.width as f32;
            let sy = fs.encoder_h as f32 / c.height as f32;
            let mut ids = Vec::with_capacity(points.len());
            let mut actions = Vec::with_capacity(points.len());
            let mut xs = Vec::with_capacity(points.len());
            let mut ys = Vec::with_capacity(points.len());
            for p in points {
                ids.push(p.id);
                actions.push(p.action);
                xs.push(p.x * sx);
                ys.push(p.y * sy);
            }
            (ids, actions, xs, ys)
        };
        self.callbacks
            .on_display_multi_touch(&ids, &actions, &xs, &ys);
    }

    fn on_key(&self, key: i32) {
        self.callbacks.log(&format!("car key {key}"));
        if key == MirrorControlChannel::<Self>::KEY_HOME {
            self.callbacks.on_close_aa();
        } else if key == MirrorControlChannel::<Self>::KEY_BACK {
            self.callbacks.on_car_key(KEYCODE_BACK);
        } else if matches!(
            key,
            KEYCODE_BACK
                | KEYCODE_MEDIA_PLAY_PAUSE
                | KEYCODE_MEDIA_NEXT
                | KEYCODE_MEDIA_PREVIOUS
                | KEYCODE_VOICE_ASSIST
        ) {
            self.callbacks.on_car_key(key);
        }
    }

    fn on_car_info(&self, brand: Option<String>, model: Option<String>, car_id: Option<String>) {
        self.callbacks.on_client_info(brand, model, car_id);
    }

    fn on_data_stream_open(&self, stream: Arc<dyn MirrorStream>) {
        let encoded_so_far = {
            let mut fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            fs.data_stream = Some(stream);
            fs.config_sent = false;
            fs.waiting_for_key = true;
            fs.pending_requests = 0;
            fs.pull_queue.clear();
            fs.frames_encoded
        };
        self.callbacks.log(&format!(
            "data stream open; encoded so far={encoded_so_far}, requesting keyframe"
        ));
        self.callbacks.on_streaming();
        self.callbacks.on_request_key_frame();
        self.callbacks.on_display_redraw();
    }

    fn on_data_stream_closed(&self, stream_local_id: i32) {
        let (req, sent, enc) = {
            let mut fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            if fs
                .data_stream
                .as_ref()
                .is_some_and(|s| s.local_id() == stream_local_id)
            {
                fs.data_stream = None;
            }
            (fs.frame_requests, fs.frames_sent, fs.frames_encoded)
        };
        self.callbacks.log(&format!(
            "data stream closed; requests={req} sent={sent} encoded={enc}"
        ));
    }

    fn on_frame_requested(&self, stream: Arc<dyn MirrorStream>) {
        let mut send_wire: Option<(Vec<u8>, Option<String>)> = None;
        let (req_num, q_len, sent_before) = {
            let mut fs = self.frame_state.lock().unwrap_or_else(|e| e.into_inner());
            fs.frame_requests += 1;
            let req_num = fs.frame_requests;
            if let Some(next) = fs.pull_queue.pop_front() {
                send_wire = Some(Self::prepare_frame_locked(&mut fs, &next));
                (req_num, 0, 0)
            } else {
                fs.pending_requests += 1;
                (req_num, fs.pull_queue.len(), fs.frames_sent)
            }
        };
        if let Some((wire, slog)) = send_wire {
            stream.write(&wire);
            if let Some(line) = slog {
                self.callbacks.log(&line);
            }
            return;
        }
        if req_num <= 3 || req_num.is_multiple_of(100) {
            self.callbacks
                .log(&format!("frame request #{req_num} (queued={q_len})"));
        }
        self.schedule_starvation_check(stream, sent_before);
    }
}

/// Starts a 200ms starvation timer for `CarSession` (to be invoked when wrapping `Arc<CarSession>`).
pub fn spawn_starvation_watchdog(
    session: &Arc<CarSession>,
    stream: Arc<dyn MirrorStream>,
    sent_before: u64,
) {
    let weak = Arc::downgrade(session);
    let _ = std::thread::Builder::new()
        .name("CarSession-stall".to_string())
        .spawn(move || {
            std::thread::sleep(Duration::from_millis(CarSession::ENCODER_STALL_MS));
            let Some(sess) = weak.upgrade() else {
                return;
            };
            let mut redraw = false;
            {
                let mut fs = sess.frame_state.lock().unwrap_or_else(|e| e.into_inner());
                let same_stream = fs
                    .data_stream
                    .as_ref()
                    .is_some_and(|s| s.local_id() == stream.local_id());
                if fs.frames_sent == sent_before && fs.pending_requests > 0 && same_stream {
                    fs.pending_requests -= 1;
                    redraw = true;
                }
            }
            if redraw {
                stream.write(&MirrorDataChannel::<CarSession>::NO_FRAME);
                sess.callbacks.on_display_redraw();
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mirror::test_helpers::FakeStream;

    struct DummyCb;
    impl CarSessionCallbacks for DummyCb {
        fn log(&self, _line: &str) {}
        fn log_bytes(&self, _dir: &str, _bytes: &[u8]) {}
        fn verbose_logging(&self) -> bool {
            false
        }
        fn hex_preview(&self, _data: &[u8]) -> String {
            String::new()
        }
        fn video_bitrate_kbps(&self) -> i32 {
            6000
        }
        fn query_gps_json(&self) -> Vec<u8> {
            br#"{"status":false}"#.to_vec()
        }
        fn check_network_json(&self) -> Vec<u8> {
            br#"{"status":1}"#.to_vec()
        }
        fn on_client_info(
            &self,
            _car_brand: Option<String>,
            _car_model: Option<String>,
            _car_id: Option<String>,
        ) {
        }
        fn on_configure_encoder(&self, _w: i32, _h: i32, _fps: i32, _br: i32) {}
        fn on_request_key_frame(&self) {}
        fn on_display_touch(&self, _action: i32, _x: f32, _y: f32) {}
        fn on_display_redraw(&self) {}
        fn on_close_aa(&self) {}
        fn on_streaming(&self) {}
        fn on_transport_closed(&self, _reason: &str) {}
        fn on_mirror_frame_stats(&self, _size: usize) {}
        fn on_mirror_frame_dropped(&self, _count: u64) {}
    }

    #[test]
    fn detects_listening_server_without_connecting() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();
        for _ in 0..5 {
            assert!(is_listening(port));
        }
        assert!(
            matches!(listener.accept(), Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock),
            "is_listening must NEVER open a TCP connection to the listening server"
        );
        drop(listener);
        assert!(!is_listening(port));

        if let Ok(v6) = TcpListener::bind("[::1]:0") {
            v6.set_nonblocking(true).unwrap();
            let p6 = v6.local_addr().unwrap().port();
            assert!(is_listening(p6));
            assert!(
                matches!(v6.accept(), Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock)
            );
            drop(v6);
        }
    }

    #[test]
    fn released_or_closed_never_reopens_by_itself() {
        assert!(!may_auto_open_aa(true, CarScreen::Starting));
        assert!(!may_auto_open_aa(false, CarScreen::Closed));
        assert!(may_auto_open_aa(false, CarScreen::Starting));
    }

    #[test]
    fn still_screen_that_answers_is_not_stalled() {
        assert!(!aa_stalled(5_000, 60_000, 10_000));
        assert!(aa_stalled(10_001, 10_001, 10_000));
        assert!(aa_stalled(0, 90_001, 10_000));
    }

    #[test]
    fn server_counts_as_lost_after_thirty_seconds() {
        assert!(!lost_server(false, 29_999));
        assert!(lost_server(false, 30_000));
        assert!(!lost_server(true, 60_000));
    }

    #[test]
    fn pull_mode_waits_for_keyframe_and_prepends_codec_config() {
        let session = CarSession::new(DeviceInfo::default(), Arc::new(DummyCb));
        session.on_capture_config(CaptureConfig {
            width: 1920,
            height: 720,
            want_fps: 0,
            want_encoder: 2,
            bit_rate: 4_000_000,
            orientation: 1,
            display_id: 0,
            support_extend_protocol: 0,
            align: 16,
        });
        session.mark_encoder_ready(true);
        let stream = FakeStream::new(1);
        session.on_data_stream_open(stream.clone());

        session.on_encoded_frame(&[0, 0, 0, 1, 0x67, 0x42], true, false);
        // P-frame before keyframe must be dropped
        session.on_encoded_frame(&[0, 0, 0, 1, 0x41, 0x9A], false, false);
        assert!(stream.written.lock().unwrap().is_empty());

        // Request frame, then feed IDR -> gets [codecConfig][IDR]
        session.on_frame_requested(stream.clone());
        session.on_encoded_frame(&[0, 0, 0, 1, 0x65, 0x88], false, true);
        let written = stream.written.lock().unwrap();
        assert_eq!(1, written.len());
        assert_eq!(20, written[0].len()); // (4+6) + (4+6)
    }

    #[test]
    fn adaptive_bitrate_steps_down_and_recovers() {
        let t0 = Instant::now();
        let mut ab = AdaptiveBitrate::new(8_000_000, t0);
        let d1 = ab.on_congestion(t0).unwrap();
        assert_eq!(6_000_000, d1);
        // Too soon -> no double step-down within 2 s
        assert!(ab.on_congestion(t0 + Duration::from_secs(1)).is_none());
        let d2 = ab.on_congestion(t0 + Duration::from_secs(2)).unwrap();
        assert_eq!(4_500_000, d2);
        // Clean window < 5 s -> no ramp yet
        assert!(ab.on_healthy(t0 + Duration::from_secs(6)).is_none());
        // Clean >= 5 s after last congestion -> ramps up
        let u1 = ab.on_healthy(t0 + Duration::from_secs(8)).unwrap();
        assert!(u1 > 4_500_000 && u1 <= 8_000_000);
    }

    #[test]
    fn pxc_client_info_deduplicates_brand_and_model() {
        let val = serde_json::json!({
            "carBrand": "Geely",
            "carModel": "Geely Emgrand 2027",
            "carUUID": "geely-uuid"
        });
        let (b, m, id) = parse_pxc_client_info(&val);
        assert_eq!(Some("Geely".to_string()), b);
        assert_eq!(Some("Geely Emgrand 2027".to_string()), m);
        assert_eq!(Some("geely-uuid".to_string()), id);

        let val2 = serde_json::json!({
            "carBrand": "Geely",
            "carName": "Emgrand",
        });
        let (_, m2, _) = parse_pxc_client_info(&val2);
        assert_eq!(Some("Geely Emgrand".to_string()), m2);
    }

    #[test]
    fn key_back_forwards_to_aa_while_key_home_closes() {
        struct RecCb {
            keys: Mutex<Vec<i32>>,
            closed: AtomicBool,
        }
        impl CarSessionCallbacks for RecCb {
            fn log(&self, _line: &str) {}
            fn log_bytes(&self, _dir: &str, _bytes: &[u8]) {}
            fn verbose_logging(&self) -> bool {
                false
            }
            fn hex_preview(&self, _data: &[u8]) -> String {
                String::new()
            }
            fn video_bitrate_kbps(&self) -> i32 {
                8000
            }
            fn query_gps_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn check_network_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn on_client_info(&self, _: Option<String>, _: Option<String>, _: Option<String>) {}
            fn on_configure_encoder(&self, _: i32, _: i32, _: i32, _: i32) {}
            fn on_request_key_frame(&self) {}
            fn on_display_touch(&self, _: i32, _: f32, _: f32) {}
            fn on_display_redraw(&self) {}
            fn on_car_key(&self, android_keycode: i32) {
                self.keys.lock().unwrap().push(android_keycode);
            }
            fn on_close_aa(&self) {
                self.closed.store(true, Ordering::SeqCst);
            }
            fn on_streaming(&self) {}
            fn on_transport_closed(&self, _reason: &str) {}
            fn on_mirror_frame_stats(&self, _size: usize) {}
            fn on_mirror_frame_dropped(&self, _count: u64) {}
        }

        let cb = Arc::new(RecCb {
            keys: Mutex::new(Vec::new()),
            closed: AtomicBool::new(false),
        });
        let session = CarSession::new(DeviceInfo::default(), cb.clone());
        session.on_key(MirrorControlChannel::<CarSession>::KEY_BACK);
        assert_eq!(vec![KEYCODE_BACK], *cb.keys.lock().unwrap());
        assert!(!cb.closed.load(Ordering::SeqCst));

        session.on_key(MirrorControlChannel::<CarSession>::KEY_HOME);
        assert!(cb.closed.load(Ordering::SeqCst));
    }

    #[test]
    fn adaptive_bitrate_cable_requires_two_hits() {
        let t0 = Instant::now();
        let mut ab = AdaptiveBitrate::new(8_000_000, t0);
        // First cable hiccup must not immediately drop bitrate.
        assert!(ab.on_congestion_with_threshold(t0, 2).is_none());
        // Second hiccup within 3 s triggers step-down.
        let dropped = ab
            .on_congestion_with_threshold(t0 + Duration::from_secs(1), 2)
            .unwrap();
        assert_eq!(6_000_000, dropped);
    }

    #[test]
    fn fps_preference_sync_uses_car_fps_when_auto() {
        struct FpsCb {
            pref: i32,
            got_fps: Mutex<Vec<i32>>,
        }
        impl CarSessionCallbacks for FpsCb {
            fn log(&self, _line: &str) {}
            fn log_bytes(&self, _dir: &str, _bytes: &[u8]) {}
            fn verbose_logging(&self) -> bool {
                false
            }
            fn hex_preview(&self, _data: &[u8]) -> String {
                String::new()
            }
            fn video_bitrate_kbps(&self) -> i32 {
                8000
            }
            fn video_fps_preference(&self) -> i32 {
                self.pref
            }
            fn query_gps_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn check_network_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn on_client_info(&self, _: Option<String>, _: Option<String>, _: Option<String>) {}
            fn on_configure_encoder(&self, _: i32, _: i32, fps: i32, _: i32) {
                self.got_fps.lock().unwrap().push(fps);
            }
            fn on_request_key_frame(&self) {}
            fn on_display_touch(&self, _: i32, _: f32, _: f32) {}
            fn on_display_redraw(&self) {}
            fn on_close_aa(&self) {}
            fn on_streaming(&self) {}
            fn on_transport_closed(&self, _reason: &str) {}
            fn on_mirror_frame_stats(&self, _size: usize) {}
            fn on_mirror_frame_dropped(&self, _count: u64) {}
        }

        let cb = Arc::new(FpsCb {
            pref: 0,
            got_fps: Mutex::new(Vec::new()),
        });
        let session = CarSession::new(DeviceInfo::default(), cb.clone());
        session.on_capture_config(CaptureConfig {
            width: 1920,
            height: 720,
            want_fps: 30,
            want_encoder: 2,
            bit_rate: 8_000_000,
            orientation: 0,
            display_id: 0,
            support_extend_protocol: 0,
            align: 2,
        });
        assert_eq!(vec![30], *cb.got_fps.lock().unwrap());
        assert_eq!(30, CarScreenInfo::fps());
    }

    #[test]
    fn auto_bitrate_matches_car_request_with_safe_headroom() {
        struct AutoBrCb {
            got_br: Mutex<Vec<i32>>,
        }
        impl CarSessionCallbacks for AutoBrCb {
            fn log(&self, _line: &str) {}
            fn log_bytes(&self, _dir: &str, _bytes: &[u8]) {}
            fn verbose_logging(&self) -> bool {
                false
            }
            fn hex_preview(&self, _data: &[u8]) -> String {
                String::new()
            }
            fn video_bitrate_kbps(&self) -> i32 {
                0
            }
            fn query_gps_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn check_network_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn on_client_info(&self, _: Option<String>, _: Option<String>, _: Option<String>) {}
            fn on_configure_encoder(&self, _: i32, _: i32, _: i32, br: i32) {
                self.got_br.lock().unwrap().push(br);
            }
            fn on_request_key_frame(&self) {}
            fn on_display_touch(&self, _: i32, _: f32, _: f32) {}
            fn on_display_redraw(&self) {}
            fn on_close_aa(&self) {}
            fn on_streaming(&self) {}
            fn on_transport_closed(&self, _reason: &str) {}
            fn on_mirror_frame_stats(&self, _size: usize) {}
            fn on_mirror_frame_dropped(&self, _count: u64) {}
        }

        let cb = Arc::new(AutoBrCb {
            got_br: Mutex::new(Vec::new()),
        });
        let session = CarSession::new(DeviceInfo::default(), cb.clone());
        // Geely Emgrand requests 3_801_600 bps -> matched exactly at 3_801_600 bps
        session.on_capture_config(CaptureConfig {
            width: 1760,
            height: 720,
            want_fps: 60,
            want_encoder: 3,
            bit_rate: 3_801_600,
            orientation: 0,
            display_id: 0,
            support_extend_protocol: 0,
            align: 2,
        });
        // Car requests 10 Mbps -> clamped to 6 Mbps
        session.on_capture_config(CaptureConfig {
            width: 1920,
            height: 720,
            want_fps: 60,
            want_encoder: 3,
            bit_rate: 10_000_000,
            orientation: 0,
            display_id: 0,
            support_extend_protocol: 0,
            align: 2,
        });
        // Car requests 0 -> default 6 Mbps
        session.on_capture_config(CaptureConfig {
            width: 1280,
            height: 720,
            want_fps: 30,
            want_encoder: 3,
            bit_rate: 0,
            orientation: 0,
            display_id: 0,
            support_extend_protocol: 0,
            align: 2,
        });
        assert_eq!(
            vec![3_801_600, 6_000_000, 6_000_000],
            *cb.got_br.lock().unwrap()
        );
    }

    #[test]
    fn stress_car_session_with_real_qd_slow_writer_500_frames_zero_deadlock() {
        use std::sync::atomic::AtomicUsize;

        struct SlowUsbWriter {
            bytes_written: Arc<AtomicUsize>,
        }
        impl Write for SlowUsbWriter {
            fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
                // Intentionally slow (1ms per write) to guarantee QD queue backpressure triggers
                // `host.on_start_video()` while `CarSession::on_encoded_frame` is executing.
                std::thread::sleep(Duration::from_millis(1));
                self.bytes_written.fetch_add(buf.len(), Ordering::SeqCst);
                Ok(buf.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }

        struct BlockingReader {
            closed: Arc<AtomicBool>,
            rx: Arc<Mutex<VecDeque<Vec<u8>>>>,
        }
        impl Read for BlockingReader {
            fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
                loop {
                    if self.closed.load(Ordering::SeqCst) {
                        return Ok(0);
                    }
                    if let Some(chunk) = self.rx.lock().unwrap().pop_front() {
                        let n = chunk.len().min(buf.len());
                        buf[..n].copy_from_slice(&chunk[..n]);
                        return Ok(n);
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
            }
        }

        struct CountingCb {
            streaming: Arc<AtomicBool>,
            key_requests: Arc<AtomicUsize>,
        }
        impl CarSessionCallbacks for CountingCb {
            fn log(&self, _line: &str) {}
            fn log_bytes(&self, _dir: &str, _bytes: &[u8]) {}
            fn verbose_logging(&self) -> bool {
                false
            }
            fn hex_preview(&self, _data: &[u8]) -> String {
                String::new()
            }
            fn video_bitrate_kbps(&self) -> i32 {
                0
            }
            fn query_gps_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn check_network_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn on_client_info(&self, _: Option<String>, _: Option<String>, _: Option<String>) {}
            fn on_configure_encoder(&self, _: i32, _: i32, _: i32, _: i32) {}
            fn on_request_key_frame(&self) {
                self.key_requests.fetch_add(1, Ordering::SeqCst);
            }
            fn on_display_touch(&self, _: i32, _: f32, _: f32) {}
            fn on_display_redraw(&self) {}
            fn on_close_aa(&self) {}
            fn on_streaming(&self) {
                self.streaming.store(true, Ordering::SeqCst);
            }
            fn on_transport_closed(&self, _reason: &str) {}
            fn on_mirror_frame_stats(&self, _size: usize) {}
            fn on_mirror_frame_dropped(&self, _count: u64) {}
        }

        let streaming = Arc::new(AtomicBool::new(false));
        let key_requests = Arc::new(AtomicUsize::new(0));
        let cb = Arc::new(CountingCb {
            streaming: Arc::clone(&streaming),
            key_requests: Arc::clone(&key_requests),
        });
        let session = CarSession::new(DeviceInfo::default(), cb);

        let rx = Arc::new(Mutex::new(VecDeque::from(vec![
            crate::qd::QdFrames::json(
                crate::qd::QdFrames::TYPE_CMD,
                r#"{"CMD":"CAR_INFO","PARA":{"CarWidth":1760,"CarHeight":720,"MirrorTypeReq":2}}"#,
            ),
            crate::qd::QdFrames::json(
                crate::qd::QdFrames::TYPE_CMD,
                r#"{"CMD":"VIDEO_ARGS","PARA":{"EncodingType":3,"FrameRate":60,"BitRate":3801600,"FrameInterval":2}}"#,
            ),
            crate::qd::QdFrames::json(
                crate::qd::QdFrames::TYPE_CMD,
                r#"{"CMD":"VIDEO_CTRL","PARA":{"PlayStatus":1}}"#,
            ),
        ])));
        let closed = Arc::new(AtomicBool::new(false));
        let bytes_written = Arc::new(AtomicUsize::new(0));

        let closed_hook = Arc::clone(&closed);
        session.start_cable_with_close_hook(
            true,
            Box::new(BlockingReader {
                closed: Arc::clone(&closed),
                rx,
            }),
            Box::new(SlowUsbWriter {
                bytes_written: Arc::clone(&bytes_written),
            }),
            Box::new(move || closed_hook.store(true, Ordering::SeqCst)),
        );

        let deadline = Instant::now() + Duration::from_secs(3);
        while !streaming.load(Ordering::SeqCst) && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(streaming.load(Ordering::SeqCst), "QD stream never opened");
        session.mark_encoder_ready(true);

        let sps_pps = vec![0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, 0, 0, 0, 1, 0x68, 0xCE];
        let mut idr = vec![0u8; 1024];
        idr[3] = 1;
        idr[4] = 0x65;
        let mut pframe = vec![0u8; 512];
        pframe[3] = 1;
        pframe[4] = 0x41;

        session.on_encoded_frame(&sps_pps, true, false);
        for i in 0..500usize {
            let key = i % 30 == 0;
            session.on_encoded_frame(if key { &idr } else { &pframe }, false, key);
        }

        session.stop();
        assert!(closed.load(Ordering::SeqCst));
        assert!(bytes_written.load(Ordering::SeqCst) > 0);
        assert!(
            key_requests.load(Ordering::SeqCst) >= 1,
            "expected at least one keyframe request without storming"
        );
        assert!(
            key_requests.load(Ordering::SeqCst) <= 5,
            "keyframe requests must be rate-limited (got {})",
            key_requests.load(Ordering::SeqCst)
        );
    }

    #[test]
    fn keyframe_request_cooldown_prevents_storm_under_sustained_lag() {
        use std::sync::atomic::AtomicUsize;

        struct LaggingStream;
        impl MirrorStream for LaggingStream {
            fn local_id(&self) -> i32 {
                1
            }
            fn is_closed(&self) -> bool {
                false
            }
            fn write(&self, _data: &[u8]) {}
            fn backlog_age_ms(&self) -> i64 {
                500
            }
            fn clear_backlog(&self) {}
        }

        struct KeyCountCb {
            reqs: Arc<AtomicUsize>,
        }
        impl CarSessionCallbacks for KeyCountCb {
            fn log(&self, _: &str) {}
            fn log_bytes(&self, _: &str, _: &[u8]) {}
            fn verbose_logging(&self) -> bool {
                false
            }
            fn hex_preview(&self, _: &[u8]) -> String {
                String::new()
            }
            fn video_bitrate_kbps(&self) -> i32 {
                0
            }
            fn query_gps_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn check_network_json(&self) -> Vec<u8> {
                Vec::new()
            }
            fn on_client_info(&self, _: Option<String>, _: Option<String>, _: Option<String>) {}
            fn on_configure_encoder(&self, _: i32, _: i32, _: i32, _: i32) {}
            fn on_request_key_frame(&self) {
                self.reqs.fetch_add(1, Ordering::SeqCst);
            }
            fn on_display_touch(&self, _: i32, _: f32, _: f32) {}
            fn on_display_redraw(&self) {}
            fn on_close_aa(&self) {}
            fn on_streaming(&self) {}
            fn on_transport_closed(&self, _: &str) {}
            fn on_mirror_frame_stats(&self, _: usize) {}
            fn on_mirror_frame_dropped(&self, _: u64) {}
        }

        let reqs = Arc::new(AtomicUsize::new(0));
        let session = CarSession::new(
            DeviceInfo::default(),
            Arc::new(KeyCountCb {
                reqs: Arc::clone(&reqs),
            }),
        );
        session.on_capture_config(CaptureConfig {
            width: 1760,
            height: 720,
            want_fps: 60,
            want_encoder: 3,
            bit_rate: 3_801_600,
            orientation: 0,
            display_id: 0,
            support_extend_protocol: 0,
            align: 2,
        });
        session.mark_encoder_ready(true);
        session.on_data_stream_open(Arc::new(LaggingStream));
        reqs.store(0, Ordering::SeqCst);

        // Feed 300 consecutive P-frames while backlog is 500ms: cooldown must cap requests to 1!
        let pframe = [0u8, 0, 0, 1, 0x41, 0x9A];
        for _ in 0..300 {
            session.on_encoded_frame(&pframe, false, false);
        }
        assert_eq!(
            1,
            reqs.load(Ordering::SeqCst),
            "cooldown must collapse 300 congested P-frames into exactly 1 keyframe request"
        );
    }
}
