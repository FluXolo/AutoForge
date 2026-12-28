//! Android Auto head-unit receiver state machine (`AaSessionProbe.kt` port).

use std::collections::HashMap;
use std::io::{self, Cursor, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use rustls::pki_types::ServerName;
use rustls::ClientConnection;

use crate::framing::AaFraming;
use crate::identity::AaIdentity;
use crate::protobuf::{parse_fields, ProtobufWriter};
use crate::service_discovery::{AaServiceDiscovery, ServiceDiscoveryConfig};
use crate::tls_channel::{AaTlsChannel, TlsChannelError};

const SHUTDOWN_ACK_TIMEOUT_MS: u64 = 1_000;
const LOOPBACK_HANDSHAKE_TIMEOUT_MS: u64 = 3_500;
const RELAY_HANDSHAKE_TIMEOUT_MS: u64 = 6_000;
const UNRESPONSIVE_VERSION_TIMEOUT_STREAK: usize = 2;
const SENSOR_SPEED: i64 = 3;
const SENSOR_PARKING_BRAKE: i64 = 7;
const SENSOR_GEAR: i64 = 8;
const SENSOR_NIGHT_MODE: i64 = 10;
const SENSOR_DRIVING_STATUS: i64 = 13;
const DRIVING_STATUS_UNRESTRICTED: i32 = 0;
const GEAR_PARK: i32 = 101;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TouchPointer {
    pub x: i32,
    pub y: i32,
    pub pointer_id: i32,
}

#[derive(Debug, Clone)]
pub struct AaSessionConfig {
    pub host: String,
    pub port: u16,
    pub connect_timeout_ms: u64,
    pub read_timeout_ms: u64,
    /// Optional faster read timeout strictly for Rung 1 (`VERSION_REQUEST`) & Rung 2 (TLS).
    /// `0` auto-selects 3.5 s on loopback (`127.0.0.1`) and 6 s over Wi-Fi relay.
    pub handshake_timeout_ms: u64,
    pub max_messages: usize,
    pub version_major: Option<u16>,
    pub version_minor: Option<u16>,
    pub max_attempts: usize,
    pub retry_delay_ms: u64,
    pub preview: bool,
    pub relay_pin: Option<String>,
}

impl Default for AaSessionConfig {
    fn default() -> Self {
        Self {
            host: "127.0.0.1".to_string(),
            port: 5277,
            connect_timeout_ms: 5_000,
            read_timeout_ms: 15_000,
            handshake_timeout_ms: 0,
            max_messages: 2_000,
            version_major: None,
            version_minor: None,
            max_attempts: 8,
            retry_delay_ms: 2_000,
            preview: false,
            relay_pin: None,
        }
    }
}

pub trait AaSessionCallbacks: Send + Sync + 'static {
    fn log(&self, line: &str);
    fn log_bytes(&self, direction: &str, bytes: &[u8]);
    fn verbose_logging(&self) -> bool;
    fn hex_preview(&self, data: &[u8]) -> String;
    fn night_mode(&self) -> Option<bool>;
    fn bypass_driving_lock(&self) -> bool {
        true
    }
    fn resolve_discovery_config(&self) -> ServiceDiscoveryConfig;
    fn on_established(&self);
    fn on_gave_up(&self);
    /// Fired when TCP accepts connections on `host:port` but sends zero bytes in response
    /// to `VERSION_REQUEST` twice in a row (wedged/zombie AA head unit server).
    fn on_server_unresponsive(&self) {}
    fn on_video_frame(&self, timestamp_us: i64, nal: &[u8]);
    fn on_audio_codec_config(&self, csd0: &[u8]);
    fn on_audio_frame(&self, frame: &[u8]);
    fn on_audio_stop(&self);
    fn on_mic_start(&self);
    fn on_mic_stop(&self);
}

enum AttemptError {
    Retryable(String),
    VersionTimeout(String),
    Fatal(String),
}

enum AttemptOutcome {
    Continue,
    VersionTimeout,
    Stop,
}

enum TouchCmd {
    Touch {
        pointers: Vec<TouchPointer>,
        action_index: i32,
        action: i32,
    },
    Key {
        keycode: i32,
        down: bool,
    },
    NightMode(bool),
    RequestKeyFrame,
    Keepalive,
    Ping,
    Stop,
}

enum MediaCmd {
    Video(i64, Vec<u8>),
    Stop,
}

enum AudioCmd {
    CodecConfig(Vec<u8>),
    Frame(Vec<u8>),
    Stop,
}

pub struct AaSession {
    config: AaSessionConfig,
    identity: AaIdentity,
    callbacks: Arc<dyn AaSessionCallbacks>,

    running: AtomicBool,
    draining: AtomicBool,
    ever_established: AtomicBool,
    is_connection_active: AtomicBool,
    has_received_video: AtomicBool,
    video_this_connection: AtomicBool,
    last_video_frame_at_ms: AtomicI64,
    last_message_at_ms: AtomicI64,

    active_channel: Mutex<Option<Arc<AaTlsChannel<TcpStream, TcpStream>>>>,
    socket: Mutex<Option<TcpStream>>,
    sensor_channel_open: AtomicBool,
    last_night_sent: Mutex<Option<bool>>,
    cached_codec_config: Mutex<Option<Vec<u8>>>,
    cached_keyframe: Mutex<Option<Vec<u8>>>,
    av_ack_session: Mutex<HashMap<u8, i32>>,
    shutdown_ack: (Mutex<bool>, Condvar),

    touch_tx: Mutex<Option<Sender<TouchCmd>>>,
    media_tx: Mutex<Option<Sender<MediaCmd>>>,
    audio_tx: Mutex<Option<Sender<AudioCmd>>>,
}

impl AaSession {
    pub fn new(
        config: AaSessionConfig,
        identity: AaIdentity,
        callbacks: Arc<dyn AaSessionCallbacks>,
    ) -> Arc<Self> {
        Arc::new(Self {
            config,
            identity,
            callbacks,
            running: AtomicBool::new(false),
            draining: AtomicBool::new(false),
            ever_established: AtomicBool::new(false),
            is_connection_active: AtomicBool::new(false),
            has_received_video: AtomicBool::new(false),
            video_this_connection: AtomicBool::new(false),
            last_video_frame_at_ms: AtomicI64::new(0),
            last_message_at_ms: AtomicI64::new(0),
            active_channel: Mutex::new(None),
            socket: Mutex::new(None),
            sensor_channel_open: AtomicBool::new(false),
            last_night_sent: Mutex::new(None),
            cached_codec_config: Mutex::new(None),
            cached_keyframe: Mutex::new(None),
            av_ack_session: Mutex::new(HashMap::new()),
            shutdown_ack: (Mutex::new(false), Condvar::new()),
            touch_tx: Mutex::new(None),
            media_tx: Mutex::new(None),
            audio_tx: Mutex::new(None),
        })
    }

    pub fn is_connection_active(&self) -> bool {
        self.is_connection_active.load(Ordering::SeqCst)
    }

    pub fn has_received_video(&self) -> bool {
        self.has_received_video.load(Ordering::SeqCst)
    }

    pub fn last_video_frame_at_ms(&self) -> i64 {
        self.last_video_frame_at_ms.load(Ordering::SeqCst)
    }

    pub fn last_message_at_ms(&self) -> i64 {
        self.last_message_at_ms.load(Ordering::SeqCst)
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::SeqCst)
    }

    /// Replays cached SPS/PPS + last IDR keyframe to `callbacks.on_video_frame` on reattach.
    pub fn replay_cached_video(&self) {
        if let Some(cfg) = self
            .cached_codec_config
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
        {
            self.callbacks.on_video_frame(0, &cfg);
        }
        if let Some(idr) = self
            .cached_keyframe
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
        {
            self.callbacks.on_video_frame(0, &idr);
        }
    }

    pub fn start(self: &Arc<Self>) -> bool {
        if self
            .running
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return false;
        }
        self.callbacks.log(&format!(
            "=== AA session probe {}:{}",
            self.config.host, self.config.port
        ));
        self.last_video_frame_at_ms
            .store(now_millis(), Ordering::SeqCst);

        self.spawn_executors();

        let me = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("AaSessionProbe".to_string())
            .spawn(move || me.run_loop());
        true
    }

    fn spawn_executors(self: &Arc<Self>) {
        let (ttx, trx) = mpsc::channel::<TouchCmd>();
        *self.touch_tx.lock().unwrap_or_else(|e| e.into_inner()) = Some(ttx);
        let me_touch = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("AaSessionProbe-touch".to_string())
            .spawn(move || {
                while let Ok(cmd) = trx.recv() {
                    match cmd {
                        TouchCmd::Touch {
                            pointers,
                            action_index,
                            action,
                        } => me_touch.handle_send_touch(&pointers, action_index, action),
                        TouchCmd::Key { keycode, down } => me_touch.handle_send_key(keycode, down),
                        TouchCmd::NightMode(night) => {
                            if let Some(ch) = me_touch
                                .active_channel
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .clone()
                            {
                                *me_touch
                                    .last_night_sent
                                    .lock()
                                    .unwrap_or_else(|e| e.into_inner()) = Some(night);
                                me_touch.send_night_sensor(&ch, night);
                            }
                        }
                        TouchCmd::RequestKeyFrame => {
                            if let Some(ch) = me_touch
                                .active_channel
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .clone()
                            {
                                let focus = ProtobufWriter::new().int(1, 1).bool(2, true).build();
                                let _ = ch.send_channel_specific(
                                    AaServiceDiscovery::CHANNEL_MEDIA_SINK_VIDEO as u8,
                                    AaFraming::MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION,
                                    &focus,
                                    &|line| me_touch.callbacks.log(line),
                                );
                            }
                        }
                        TouchCmd::Keepalive => {
                            if let Some(ch) = me_touch
                                .active_channel
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .clone()
                            {
                                if me_touch.sensor_channel_open.load(Ordering::SeqCst) {
                                    me_touch.send_combined_parked_sensors(&ch);
                                }
                                if let Some(night) = me_touch.callbacks.night_mode() {
                                    let mut guard = me_touch
                                        .last_night_sent
                                        .lock()
                                        .unwrap_or_else(|e| e.into_inner());
                                    if *guard != Some(night) {
                                        *guard = Some(night);
                                        drop(guard);
                                        me_touch.send_night_sensor(&ch, night);
                                    }
                                }
                            }
                        }
                        TouchCmd::Ping => {
                            if let Some(ch) = me_touch
                                .active_channel
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .clone()
                            {
                                me_touch.send_ping(&ch);
                            }
                        }
                        TouchCmd::Stop => break,
                    }
                }
            });

        let (mtx, mrx) = mpsc::channel::<MediaCmd>();
        *self.media_tx.lock().unwrap_or_else(|e| e.into_inner()) = Some(mtx);
        let cb_media = Arc::clone(&self.callbacks);
        let _ = std::thread::Builder::new()
            .name("AaSessionProbe-media".to_string())
            .spawn(move || {
                while let Ok(cmd) = mrx.recv() {
                    match cmd {
                        MediaCmd::Video(ts, nal) => cb_media.on_video_frame(ts, &nal),
                        MediaCmd::Stop => break,
                    }
                }
            });

        let (atx, arx) = mpsc::channel::<AudioCmd>();
        *self.audio_tx.lock().unwrap_or_else(|e| e.into_inner()) = Some(atx);
        let cb_audio = Arc::clone(&self.callbacks);
        let _ = std::thread::Builder::new()
            .name("AaSessionProbe-audio".to_string())
            .spawn(move || {
                while let Ok(cmd) = arx.recv() {
                    match cmd {
                        AudioCmd::CodecConfig(csd0) => cb_audio.on_audio_codec_config(&csd0),
                        AudioCmd::Frame(frame) => cb_audio.on_audio_frame(&frame),
                        AudioCmd::Stop => break,
                    }
                }
            });
    }

    pub fn stop(self: &Arc<Self>) {
        let ch = self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        self.draining.store(ch.is_some(), Ordering::SeqCst);
        if self
            .running
            .compare_exchange(true, false, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            self.draining.store(false, Ordering::SeqCst);
            return;
        }
        self.callbacks.log("=== session probe stopped");

        let me = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("AaSessionProbe-stop".to_string())
            .spawn(move || {
                if let Some(ch) = ch {
                    let reason = ProtobufWriter::new().int(1, 1).build(); // ShutdownReason.USER_SELECTION
                    let sent = ch
                        .send_control_encrypted(AaFraming::MSG_SHUTDOWN_REQUEST, &reason, &|line| {
                            me.callbacks.log(line);
                        })
                        .is_ok();
                    if sent {
                        let (lock, cvar) = &me.shutdown_ack;
                        let guard = lock.lock().unwrap_or_else(|e| e.into_inner());
                        let (ack_guard, _) = cvar
                            .wait_timeout_while(
                                guard,
                                Duration::from_millis(SHUTDOWN_ACK_TIMEOUT_MS),
                                |acked| !*acked,
                            )
                            .unwrap_or_else(|e| e.into_inner());
                        if !*ack_guard {
                            me.callbacks.log(&format!(
                                "no SHUTDOWN_RESPONSE within {SHUTDOWN_ACK_TIMEOUT_MS}ms -- closing anyway"
                            ));
                        }
                    }
                    me.draining.store(false, Ordering::SeqCst);
                }
                if let Some(sock) = me.socket.lock().unwrap_or_else(|e| e.into_inner()).take() {
                    let _ = sock.shutdown(Shutdown::Both);
                }
                me.shutdown_executors();
            });
    }

    fn shutdown_executors(&self) {
        if let Some(tx) = self
            .touch_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = tx.send(TouchCmd::Stop);
        }
        if let Some(tx) = self
            .media_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = tx.send(MediaCmd::Stop);
        }
        if let Some(tx) = self
            .audio_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = tx.send(AudioCmd::Stop);
        }
    }

    pub fn send_touch(&self, pointers: Vec<TouchPointer>, action_index: i32, action: i32) {
        if self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_none()
            || pointers.is_empty()
        {
            return;
        }
        if let Some(tx) = self
            .touch_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = tx.send(TouchCmd::Touch {
                pointers,
                action_index,
                action,
            });
        }
    }

    fn handle_send_touch(&self, pointers: &[TouchPointer], action_index: i32, action: i32) {
        let Some(ch) = self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
        else {
            return;
        };
        let mut touch_event = ProtobufWriter::new();
        for p in pointers {
            let ptr = ProtobufWriter::new()
                .int(1, p.x)
                .int(2, p.y)
                .int(3, p.pointer_id)
                .build();
            touch_event = touch_event.message(1, &ptr);
        }
        let touch_event = touch_event.int(2, action_index).int(3, action).build();
        let ts_us = now_micros();
        let report = ProtobufWriter::new()
            .varint(1, ts_us)
            .message(3, &touch_event)
            .build();
        let _ = ch.send_channel_specific(
            AaServiceDiscovery::CHANNEL_INPUT_SOURCE as u8,
            AaFraming::MSG_INPUT_REPORT,
            &report,
            &|line| self.callbacks.log(line),
        );
    }

    pub fn send_key_tap(&self, keycode: i32) {
        if self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_none()
        {
            return;
        }
        if let Some(tx) = self
            .touch_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = tx.send(TouchCmd::Key {
                keycode,
                down: true,
            });
            let _ = tx.send(TouchCmd::Key {
                keycode,
                down: false,
            });
        }
    }

    pub fn push_night_mode(&self, night: bool) {
        if self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_none()
        {
            return;
        }
        if let Some(tx) = self
            .touch_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = tx.send(TouchCmd::NightMode(night));
        }
    }

    pub fn request_key_frame(&self) {
        if self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_none()
        {
            return;
        }
        if let Some(tx) = self
            .touch_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = tx.send(TouchCmd::RequestKeyFrame);
        }
    }

    fn handle_send_key(&self, keycode: i32, down: bool) {
        let Some(ch) = self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
        else {
            return;
        };
        let report = encode_key_input_report(now_micros(), keycode, down);
        let _ = ch.send_channel_specific(
            AaServiceDiscovery::CHANNEL_INPUT_SOURCE as u8,
            AaFraming::MSG_INPUT_REPORT,
            &report,
            &|line| self.callbacks.log(line),
        );
    }

    pub fn ping(&self) {
        if self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_none()
        {
            return;
        }
        if let Some(tx) = self
            .touch_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            let _ = tx.send(TouchCmd::Ping);
        }
    }

    fn send_ping(&self, ch: &AaTlsChannel<TcpStream, TcpStream>) {
        let ping = ProtobufWriter::new()
            .varint(1, now_micros())
            .int(2, 0)
            .build();
        if let Err(e) = ch.send_control_encrypted(AaFraming::MSG_PING_REQUEST, &ping, &|line| {
            self.callbacks.log(line);
        }) {
            self.callbacks
                .log(&format!("proactive PING_REQUEST send failed: {e}"));
        }
    }

    pub fn send_mic_pcm(&self, pcm: &[u8]) {
        let Some(ch) = self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
        else {
            return;
        };
        let mut payload = Vec::with_capacity(8 + pcm.len());
        payload.extend_from_slice(&now_micros().to_be_bytes());
        payload.extend_from_slice(pcm);
        let _ = ch.send_channel_specific(
            AaServiceDiscovery::CHANNEL_MEDIA_SOURCE_MICROPHONE as u8,
            AaFraming::MSG_MEDIA_DATA,
            &payload,
            &|line| self.callbacks.log(line),
        );
    }

    fn effective_handshake_timeout_ms(&self) -> u64 {
        if self.config.handshake_timeout_ms > 0 {
            return self.config.handshake_timeout_ms;
        }
        let trimmed = self.config.host.trim();
        let is_local = trimmed.eq_ignore_ascii_case("localhost")
            || trimmed
                .trim_matches(|c| c == '[' || c == ']')
                .parse::<std::net::IpAddr>()
                .is_ok_and(|ip| ip.is_loopback());
        let has_relay = self
            .config
            .relay_pin
            .as_deref()
            .is_some_and(|p| !p.trim().is_empty());
        let cap = self.config.read_timeout_ms.max(1_000);
        if is_local && !has_relay {
            LOOPBACK_HANDSHAKE_TIMEOUT_MS.min(cap)
        } else {
            RELAY_HANDSHAKE_TIMEOUT_MS.min(cap)
        }
    }

    fn run_loop(self: &Arc<Self>) {
        let mut attempt = 0usize;
        let mut version_timeout_streak = 0usize;
        let mut triggered_unresponsive = false;
        while self.running.load(Ordering::SeqCst)
            && (self.ever_established.load(Ordering::SeqCst) || attempt < self.config.max_attempts)
        {
            attempt += 1;
            if self.ever_established.load(Ordering::SeqCst) {
                self.callbacks
                    .log("--- reconnecting (auto-reconnect, session was live before)");
            } else {
                self.callbacks.log(&format!(
                    "--- attempt {attempt}/{}",
                    self.config.max_attempts
                ));
            }
            match self.attempt_once() {
                AttemptOutcome::Stop => break,
                AttemptOutcome::VersionTimeout => {
                    version_timeout_streak += 1;
                    if !self.ever_established.load(Ordering::SeqCst)
                        && version_timeout_streak >= UNRESPONSIVE_VERSION_TIMEOUT_STREAK
                    {
                        self.callbacks.log(&format!(
                            "AA server accepted TCP but sent no VERSION_RESPONSE {version_timeout_streak}x in a row -- server wedged/unresponsive"
                        ));
                        triggered_unresponsive = true;
                        break;
                    }
                }
                AttemptOutcome::Continue => {
                    version_timeout_streak = 0;
                }
            }
            if !self.running.load(Ordering::SeqCst) {
                break;
            }
            if self.ever_established.load(Ordering::SeqCst) {
                attempt = 0;
                version_timeout_streak = 0;
            }
            let delay =
                Duration::from_millis(backoff_delay_ms(attempt, self.config.retry_delay_ms));
            let step = Duration::from_millis(50);
            let mut waited = Duration::ZERO;
            while waited < delay && self.running.load(Ordering::SeqCst) {
                let slice = (delay - waited).min(step);
                std::thread::sleep(slice);
                waited += slice;
            }
        }
        let still_running = self.running.load(Ordering::SeqCst);
        self.running.store(false, Ordering::SeqCst);
        if let Some(sock) = self.socket.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = sock.shutdown(Shutdown::Both);
        }
        self.shutdown_executors();
        if still_running {
            if triggered_unresponsive {
                self.callbacks.on_server_unresponsive();
            } else {
                self.callbacks
                    .log(&format!("gave up after {attempt} attempt(s)"));
                self.callbacks.on_gave_up();
            }
        }
    }

    fn attempt_once(self: &Arc<Self>) -> AttemptOutcome {
        let result = self.attempt_inner();
        self.is_connection_active.store(false, Ordering::SeqCst);
        self.sensor_channel_open.store(false, Ordering::SeqCst);
        *self
            .last_night_sent
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
        *self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
        *self
            .cached_codec_config
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
        *self
            .cached_keyframe
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = None;
        self.callbacks.on_mic_stop();
        self.callbacks.on_audio_stop();
        if let Some(sock) = self.socket.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = sock.shutdown(Shutdown::Both);
        }
        match result {
            Ok(_) => AttemptOutcome::Continue,
            Err(AttemptError::Fatal(e)) => {
                self.callbacks.log(&format!("fatal: {e}"));
                AttemptOutcome::Stop
            }
            Err(AttemptError::VersionTimeout(e)) => {
                self.callbacks.log(&format!("failed: {e}"));
                AttemptOutcome::VersionTimeout
            }
            Err(AttemptError::Retryable(e)) => {
                self.callbacks.log(&format!("failed: {e}"));
                AttemptOutcome::Continue
            }
        }
    }

    fn attempt_inner(self: &Arc<Self>) -> Result<bool, AttemptError> {
        let addr = resolve_socket_addr(&self.config.host, self.config.port).map_err(|e| {
            AttemptError::Retryable(format!(
                "resolve {}:{}: {e}",
                self.config.host, self.config.port
            ))
        })?;
        let mut stream = TcpStream::connect_timeout(
            &addr,
            Duration::from_millis(self.config.connect_timeout_ms),
        )
        .map_err(|e| AttemptError::Retryable(format!("tcp connect: {e}")))?;
        let _ = stream.set_nodelay(true);
        let hs_timeout_ms = self.effective_handshake_timeout_ms();
        let _ = stream.set_read_timeout(Some(Duration::from_millis(hs_timeout_ms)));
        if let Some(ref pin) = self.config.relay_pin {
            if !pin.trim().is_empty() {
                match crate::relay::client_handshake(&mut stream, pin) {
                    Ok(()) => self.callbacks.log("relay PIN accepted by main phone"),
                    Err(crate::relay::RelayError::BadPin) => {
                        return Err(AttemptError::Fatal(
                            "AA relay rejected pairing PIN".to_string(),
                        ));
                    }
                    Err(crate::relay::RelayError::NoAaServer) => {
                        return Err(AttemptError::Retryable(
                            "AA relay reachable, waiting for Android Auto server on Main Phone"
                                .to_string(),
                        ));
                    }
                    Err(e) => {
                        return Err(AttemptError::Retryable(format!("relay handshake: {e}")));
                    }
                }
            }
        }
        let sock_clone = stream
            .try_clone()
            .map_err(|e| AttemptError::Retryable(format!("clone socket: {e}")))?;
        *self.socket.lock().unwrap_or_else(|e| e.into_inner()) = Some(sock_clone);

        self.callbacks.log(&format!(
            "tcp connected {:?} -> {:?}",
            stream.local_addr().ok(),
            stream.peer_addr().ok()
        ));

        // Rung 1: version exchange
        let req = AaFraming::version_request(
            self.config
                .version_major
                .unwrap_or(AaFraming::PROTOCOL_MAJOR),
            self.config
                .version_minor
                .unwrap_or(AaFraming::PROTOCOL_MINOR),
        );
        self.callbacks.log_bytes("TX", &req);
        stream
            .write_all(&req)
            .and_then(|_| stream.flush())
            .map_err(|e| AttemptError::Retryable(format!("version write: {e}")))?;

        let response = AaFraming::read_frame(&mut stream).map_err(|e| {
            if matches!(
                e.kind(),
                io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
            ) {
                AttemptError::VersionTimeout(format!(
                    "version read timeout ({hs_timeout_ms}ms): {e}"
                ))
            } else {
                AttemptError::Retryable(format!("version read: {e}"))
            }
        })?;
        let version_id = AaFraming::control_message_id(&response.payload);
        if version_id != Some(AaFraming::MSG_VERSION_RESPONSE) || response.payload.len() < 6 {
            self.callbacks.log(&format!(
                "unexpected first reply {}",
                AaFraming::control_message_name(version_id.map(i32::from).unwrap_or(-1))
            ));
            return Ok(true);
        }
        let major = AaFraming::u16(&response.payload, 2);
        let minor = AaFraming::u16(&response.payload, 4);
        let status = if response.payload.len() >= 8 {
            AaFraming::u16(&response.payload, 6) as i32
        } else {
            -1
        };
        self.callbacks
            .log(&format!("VERSION_RESPONSE {major}.{minor} status={status}"));

        // Rung 2: encapsulated TLSv1.2 handshake
        let server_name = ServerName::try_from(self.config.host.clone())
            .unwrap_or_else(|_| ServerName::try_from("localhost".to_string()).unwrap());
        let mut conn = ClientConnection::new(self.identity.client_config_leaf_only(), server_name)
            .map_err(|e| AttemptError::Retryable(format!("tls init: {e}")))?;
        let pending = self
            .handshake(&mut conn, &mut stream)
            .map_err(AttemptError::Retryable)?;
        if !self.running.load(Ordering::SeqCst) {
            return Ok(true);
        }

        self.callbacks.log("TLS ESTABLISHED TLSv1.2");

        // Switch from the snappy handshake timeout to the steady-state session read timeout.
        let _ = stream.set_read_timeout(Some(Duration::from_millis(self.config.read_timeout_ms)));

        let reader = stream
            .try_clone()
            .map_err(|e| AttemptError::Retryable(format!("clone reader: {e}")))?;
        let channel = Arc::new(AaTlsChannel::new(conn, reader, stream, pending));
        *self
            .active_channel
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = Some(Arc::clone(&channel));

        // Rung 3: AUTH_COMPLETE
        let auth_response = ProtobufWriter::new().int(1, 0).build();
        self.callbacks.log("TX AUTH_COMPLETE status=0");
        channel
            .send_control_plain(AaFraming::MSG_AUTH_COMPLETE, &auth_response, &|line| {
                self.callbacks.log(line);
            })
            .map_err(|e| AttemptError::Retryable(format!("AUTH_COMPLETE write: {e}")))?;

        let now = now_millis();
        self.last_video_frame_at_ms.store(now, Ordering::SeqCst);
        self.last_message_at_ms.store(now, Ordering::SeqCst);
        self.video_this_connection.store(false, Ordering::SeqCst);
        self.is_connection_active.store(true, Ordering::SeqCst);

        let mut index = 0usize;
        let mut last_ping_sent_at = now_millis();
        let mut night_sensor_started = false;
        let mut phone_media_audio = false;

        // Keepalive thread sends combined parked status every 2 s even while receive_message blocks
        // on a static parked screen, preventing Android Auto from ever reverting to driving lock.
        let keepalive_stop = Arc::new(AtomicBool::new(false));
        let keepalive_stop_worker = Arc::clone(&keepalive_stop);
        let me_keepalive = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("AaSessionProbe-keepalive".to_string())
            .spawn(move || {
                while !keepalive_stop_worker.load(Ordering::SeqCst)
                    && me_keepalive.running.load(Ordering::SeqCst)
                {
                    for _ in 0..10 {
                        if keepalive_stop_worker.load(Ordering::SeqCst)
                            || !me_keepalive.running.load(Ordering::SeqCst)
                        {
                            return;
                        }
                        std::thread::sleep(Duration::from_millis(200));
                    }
                    if let Some(tx) = me_keepalive
                        .touch_tx
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .as_ref()
                    {
                        let _ = tx.send(TouchCmd::Keepalive);
                    }
                }
            });

        struct KeepaliveGuard(Arc<AtomicBool>);
        impl Drop for KeepaliveGuard {
            fn drop(&mut self) {
                self.0.store(true, Ordering::SeqCst);
            }
        }
        let _keepalive_guard = KeepaliveGuard(keepalive_stop);

        while (self.running.load(Ordering::SeqCst) || self.draining.load(Ordering::SeqCst))
            && (self.ever_established.load(Ordering::SeqCst) || index < self.config.max_messages)
        {
            index += 1;
            let loop_now = now_millis();
            if loop_now - last_ping_sent_at > 5_000 {
                last_ping_sent_at = loop_now;
                self.send_ping(&channel);
                if night_sensor_started {
                    self.send_night_if_changed(&channel);
                }
            }

            let message = match channel.receive_message(&|line| self.callbacks.log(line)) {
                Ok(m) => m,
                Err(TlsChannelError::Io(e))
                    if !self.running.load(Ordering::SeqCst)
                        && !self.draining.load(Ordering::SeqCst) =>
                {
                    let _ = e;
                    break;
                }
                Err(e) => return Err(AttemptError::Retryable(format!("receive: {e}"))),
            };
            self.last_message_at_ms
                .store(now_millis(), Ordering::SeqCst);

            if message.channel_id != AaFraming::CHANNEL_CONTROL {
                self.handle_service_message(
                    &channel,
                    message.channel_id,
                    &message.payload,
                    phone_media_audio,
                    &mut night_sensor_started,
                );
                continue;
            }

            let id = AaFraming::control_message_id(&message.payload);
            let body = if message.payload.len() >= 2 {
                &message.payload[2..]
            } else {
                &[]
            };
            let verbose = self.callbacks.verbose_logging();
            if verbose
                || !matches!(
                    id,
                    Some(AaFraming::MSG_PING_REQUEST | AaFraming::MSG_PING_RESPONSE)
                )
            {
                self.callbacks.log(&format!(
                    "MESSAGE {} ({}B, {} frame(s))",
                    AaFraming::control_message_name(id.map(i32::from).unwrap_or(-1)),
                    body.len(),
                    message.frames
                ));
            }

            match id {
                Some(AaFraming::MSG_SERVICE_DISCOVERY_REQUEST) => {
                    self.decode_discovery_request(body);
                    self.callbacks
                        .log("rung 3 reached -- phone asked for service discovery");
                    self.ever_established.store(true, Ordering::SeqCst);
                    self.callbacks.on_established();
                    let discovery_cfg = self.callbacks.resolve_discovery_config();
                    phone_media_audio = discovery_cfg.phone_media_audio;
                    let response = AaServiceDiscovery::build(&discovery_cfg);
                    self.callbacks.log(&format!(
                        "TX SERVICE_DISCOVERY_RESPONSE {}B ({})",
                        response.len(),
                        AaServiceDiscovery::describe(&discovery_cfg)
                    ));
                    self.callbacks.log_bytes("TXBODY", &response);
                    channel
                        .send_control_encrypted(
                            AaFraming::MSG_SERVICE_DISCOVERY_RESPONSE,
                            &response,
                            &|line| self.callbacks.log(line),
                        )
                        .map_err(|e| AttemptError::Retryable(format!("discovery response: {e}")))?;
                }
                Some(AaFraming::MSG_PING_REQUEST) => {
                    let _ = channel.send_control_encrypted(
                        AaFraming::MSG_PING_RESPONSE,
                        body,
                        &|line| self.callbacks.log(line),
                    );
                }
                Some(AaFraming::MSG_SHUTDOWN_REQUEST) => {
                    let reason = parse_fields(body)
                        .ok()
                        .and_then(|fs| fs.into_iter().find(|f| f.number == 1).map(|f| f.varint));
                    self.callbacks.log(&format!(
                        "RX SHUTDOWN_REQUEST reason={reason:?} -- acking and ending session (no auto-reconnect)"
                    ));
                    let _ = channel.send_control_encrypted(
                        AaFraming::MSG_SHUTDOWN_RESPONSE,
                        &[],
                        &|line| self.callbacks.log(line),
                    );
                    self.running.store(false, Ordering::SeqCst);
                }
                Some(AaFraming::MSG_SHUTDOWN_RESPONSE) => {
                    self.callbacks
                        .log("RX SHUTDOWN_RESPONSE -- phone closed the session cleanly");
                    self.draining.store(false, Ordering::SeqCst);
                    let (lock, cvar) = &self.shutdown_ack;
                    *lock.lock().unwrap_or_else(|e| e.into_inner()) = true;
                    cvar.notify_all();
                }
                Some(AaFraming::MSG_AUDIO_FOCUS_REQUEST) => {
                    let req_type = parse_fields(body)
                        .ok()
                        .and_then(|fs| fs.into_iter().find(|f| f.number == 1).map(|f| f.varint));
                    let focus_state = if req_type == Some(4) { 3 } else { 1 };
                    self.callbacks.log(&format!(
                        "RX AUDIO_FOCUS_REQUEST type={req_type:?} -> focus_state={focus_state}"
                    ));
                    let notif = ProtobufWriter::new().int(1, focus_state).build();
                    let _ = channel.send_control_encrypted(
                        AaFraming::MSG_AUDIO_FOCUS_NOTIFICATION,
                        &notif,
                        &|line| self.callbacks.log(line),
                    );
                }
                Some(AaFraming::MSG_NAV_FOCUS_REQUEST) => {
                    let req_type = parse_fields(body)
                        .ok()
                        .and_then(|fs| fs.into_iter().find(|f| f.number == 1).map(|f| f.varint));
                    self.callbacks.log(&format!(
                        "RX NAV_FOCUS_REQUEST type={req_type:?} -> granting projected"
                    ));
                    let notif = ProtobufWriter::new().int(1, 2).build();
                    let _ = channel.send_control_encrypted(
                        AaFraming::MSG_NAV_FOCUS_NOTIFICATION,
                        &notif,
                        &|line| self.callbacks.log(line),
                    );
                }
                _ => {}
            }
        }

        Ok(true)
    }

    fn handle_service_message(
        self: &Arc<Self>,
        channel: &AaTlsChannel<TcpStream, TcpStream>,
        channel_id: u8,
        payload: &[u8],
        phone_media_audio: bool,
        night_sensor_started: &mut bool,
    ) {
        let ch_id = AaFraming::control_message_id(payload);
        let ch_body = if payload.len() >= 2 {
            &payload[2..]
        } else {
            &[]
        };
        let sniffing = self.callbacks.verbose_logging();
        let quiet_channel = ch_id == Some(AaFraming::MSG_MEDIA_DATA)
            || channel_id >= 10
            || (channel_id as i32 == AaServiceDiscovery::CHANNEL_SENSOR
                && ch_id == Some(AaFraming::MSG_SENSOR_EVENT));
        if !quiet_channel || sniffing {
            let hex = if sniffing {
                format!(" {}", self.callbacks.hex_preview(ch_body))
            } else {
                String::new()
            };
            self.callbacks.log(&format!(
                "MESSAGE on {} {} ({}B){hex}",
                AaFraming::channel_name(channel_id),
                AaFraming::control_message_name(ch_id.map(i32::from).unwrap_or(-1)),
                ch_body.len()
            ));
        }

        match ch_id {
            Some(AaFraming::MSG_CHANNEL_OPEN_REQUEST) => {
                if let Ok(fields) = parse_fields(ch_body) {
                    let priority = fields.iter().find(|f| f.number == 1).map(|f| f.varint);
                    let service_id = fields.iter().find(|f| f.number == 2).map(|f| f.varint);
                    self.callbacks.log(&format!(
                        "RX CHANNEL_OPEN_REQUEST on {} priority={priority:?} service_id={service_id:?}",
                        AaFraming::channel_name(channel_id)
                    ));
                }
                let resp = ProtobufWriter::new().int(1, 0).build();
                let _ = channel.send_channel_control(
                    channel_id,
                    AaFraming::MSG_CHANNEL_OPEN_RESPONSE,
                    &resp,
                    &|line| self.callbacks.log(line),
                );
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_SENSOR {
                    self.sensor_channel_open.store(true, Ordering::SeqCst);
                    self.send_combined_parked_sensors(channel);
                }
            }
            Some(AaFraming::MSG_MEDIA_SETUP) => {
                let max_unacked = match channel_id as i32 {
                    AaServiceDiscovery::CHANNEL_MEDIA_SINK_VIDEO => 4,
                    AaServiceDiscovery::CHANNEL_MEDIA_SOURCE_MICROPHONE => 1,
                    _ => 16,
                };
                let config_bytes = ProtobufWriter::new()
                    .int(1, 2)
                    .int(2, max_unacked)
                    .int(3, 0)
                    .build();
                let response_id =
                    if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SOURCE_MICROPHONE {
                        AaFraming::MSG_MEDIA_SETUP
                    } else {
                        AaFraming::MSG_MEDIA_CONFIG
                    };
                let _ = channel.send_channel_specific(
                    channel_id,
                    response_id,
                    &config_bytes,
                    &|line| self.callbacks.log(line),
                );
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SINK_VIDEO {
                    let focus = ProtobufWriter::new().int(1, 1).bool(2, false).build();
                    let _ = channel.send_channel_specific(
                        channel_id,
                        AaFraming::MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION,
                        &focus,
                        &|line| self.callbacks.log(line),
                    );
                    if self.sensor_channel_open.load(Ordering::SeqCst) {
                        self.send_combined_parked_sensors(channel);
                    }
                }
            }
            Some(AaFraming::MSG_MEDIA_START)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SINK_VIDEO
                    || channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SINK_MEDIA_AUDIO =>
            {
                let session = parse_fields(ch_body)
                    .ok()
                    .and_then(|fs| {
                        fs.into_iter()
                            .find(|f| f.number == 1)
                            .map(|f| f.varint as i32)
                    })
                    .unwrap_or(0);
                self.av_ack_session
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .insert(channel_id, session);
                self.callbacks.log(&format!(
                    "RX MEDIA_START on {} session={session}",
                    AaFraming::channel_name(channel_id)
                ));
            }
            Some(AaFraming::MSG_MEDIA_DATA)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SINK_VIDEO =>
            {
                if ch_body.len() > 8 {
                    let mut ts_bytes = [0u8; 8];
                    ts_bytes.copy_from_slice(&ch_body[..8]);
                    let ts = i64::from_be_bytes(ts_bytes);
                    let frame = ch_body[8..].to_vec();
                    if contains_idr(&frame) {
                        *self
                            .cached_keyframe
                            .lock()
                            .unwrap_or_else(|e| e.into_inner()) = Some(frame.clone());
                    }
                    self.last_video_frame_at_ms
                        .store(now_millis(), Ordering::SeqCst);
                    self.has_received_video.store(true, Ordering::SeqCst);
                    self.video_this_connection.store(true, Ordering::SeqCst);
                    if let Some(tx) = self
                        .media_tx
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .as_ref()
                    {
                        let _ = tx.send(MediaCmd::Video(ts, frame));
                    }
                }
                self.send_av_ack(channel, channel_id);
            }
            Some(AaFraming::MSG_MEDIA_CODEC_CONFIG)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SINK_VIDEO =>
            {
                self.callbacks.log(&format!(
                    "RX MEDIA_CODEC_CONFIG on MEDIA_SINK_VIDEO ({}B)",
                    ch_body.len()
                ));
                if !ch_body.is_empty() {
                    let cfg = ch_body.to_vec();
                    *self
                        .cached_codec_config
                        .lock()
                        .unwrap_or_else(|e| e.into_inner()) = Some(cfg.clone());
                    if let Some(tx) = self
                        .media_tx
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .as_ref()
                    {
                        let _ = tx.send(MediaCmd::Video(0, cfg));
                    }
                }
                self.send_av_ack(channel, channel_id);
            }
            Some(id)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SINK_MEDIA_AUDIO
                    && (id == AaFraming::MSG_MEDIA_CODEC_CONFIG
                        || id == AaFraming::MSG_MEDIA_DATA) =>
            {
                if phone_media_audio {
                    // Phone plays media audio directly; ack and drop.
                } else if id == AaFraming::MSG_MEDIA_CODEC_CONFIG {
                    self.callbacks.log(&format!(
                        "RX MEDIA_CODEC_CONFIG on MEDIA_SINK_MEDIA_AUDIO ({}B)",
                        ch_body.len()
                    ));
                    if !ch_body.is_empty() {
                        if let Some(tx) = self
                            .audio_tx
                            .lock()
                            .unwrap_or_else(|e| e.into_inner())
                            .as_ref()
                        {
                            let _ = tx.send(AudioCmd::CodecConfig(ch_body.to_vec()));
                        }
                    }
                } else if ch_body.len() > 8 {
                    if let Some(tx) = self
                        .audio_tx
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .as_ref()
                    {
                        let _ = tx.send(AudioCmd::Frame(ch_body[8..].to_vec()));
                    }
                }
                self.send_av_ack(channel, channel_id);
            }
            Some(AaFraming::MSG_MEDIA_VIDEO_FOCUS_REQUEST) => {
                if let Ok(fields) = parse_fields(ch_body) {
                    let mode = fields.iter().find(|f| f.number == 2).map(|f| f.varint);
                    let reason = fields.iter().find(|f| f.number == 3).map(|f| f.varint);
                    self.callbacks.log(&format!(
                        "RX VIDEO_FOCUS_REQUEST mode={mode:?} reason={reason:?}"
                    ));
                    if mode == Some(2)
                        && reason != Some(1)
                        && self.video_this_connection.load(Ordering::SeqCst)
                    {
                        self.stop();
                    } else {
                        let focus = ProtobufWriter::new().int(1, 1).bool(2, false).build();
                        let _ = channel.send_channel_specific(
                            channel_id,
                            AaFraming::MSG_MEDIA_VIDEO_FOCUS_NOTIFICATION,
                            &focus,
                            &|line| self.callbacks.log(line),
                        );
                    }
                }
            }
            Some(AaFraming::MSG_MEDIA_MICROPHONE_REQUEST)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_MEDIA_SOURCE_MICROPHONE =>
            {
                let open = parse_fields(ch_body)
                    .ok()
                    .and_then(|fs| {
                        fs.into_iter()
                            .find(|f| f.number == 1)
                            .map(|f| f.varint == 1)
                    })
                    .unwrap_or(false);
                self.callbacks
                    .log(&format!("RX MICROPHONE_REQUEST open={open}"));
                let resp = ProtobufWriter::new().int(1, 0).int(2, 0).build();
                let _ = channel.send_channel_specific(
                    channel_id,
                    AaFraming::MSG_MEDIA_MICROPHONE_REQUEST,
                    &resp,
                    &|line| self.callbacks.log(line),
                );
                if open {
                    self.callbacks.on_mic_start();
                } else {
                    self.callbacks.on_mic_stop();
                }
            }
            Some(AaFraming::MSG_INPUT_BINDING_REQUEST)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_INPUT_SOURCE =>
            {
                self.callbacks.log("RX INPUT_BINDING_REQUEST -> OK");
                let resp = ProtobufWriter::new().int(1, 0).build();
                let _ = channel.send_channel_specific(
                    channel_id,
                    AaFraming::MSG_INPUT_BINDING_RESPONSE,
                    &resp,
                    &|line| self.callbacks.log(line),
                );
            }
            Some(AaFraming::MSG_SENSOR_REQUEST)
                if channel_id as i32 == AaServiceDiscovery::CHANNEL_SENSOR =>
            {
                let sensor_type = parse_fields(ch_body)
                    .ok()
                    .and_then(|fs| fs.into_iter().find(|f| f.number == 1).map(|f| f.as_i64()));
                self.callbacks.log(&format!(
                    "RX SENSOR_MESSAGE_REQUEST on SENSOR type={sensor_type:?}"
                ));
                let resp = ProtobufWriter::new().int(1, 0).build();
                let _ = channel.send_channel_specific(
                    channel_id,
                    AaFraming::MSG_SENSOR_RESPONSE,
                    &resp,
                    &|line| self.callbacks.log(line),
                );
                if let Some(st) = sensor_type {
                    if matches!(
                        st,
                        SENSOR_SPEED | SENSOR_PARKING_BRAKE | SENSOR_GEAR | SENSOR_DRIVING_STATUS
                    ) {
                        self.sensor_channel_open.store(true, Ordering::SeqCst);
                        self.callbacks
                            .log(&format!("TX SENSOR_EVENT parked (requested type={st})"));
                        self.send_combined_parked_sensors(channel);
                    } else if st == SENSOR_NIGHT_MODE {
                        *night_sensor_started = true;
                        self.send_night_if_changed(channel);
                    }
                }
            }
            _ => {}
        }
    }

    fn send_av_ack(&self, channel: &AaTlsChannel<TcpStream, TcpStream>, channel_id: u8) {
        let session = self
            .av_ack_session
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&channel_id)
            .copied()
            .unwrap_or(0);
        let ack = ProtobufWriter::new().int(1, session).int(2, 1).build();
        if let Err(e) =
            channel.send_channel_specific(channel_id, AaFraming::MSG_AV_MEDIA_ACK, &ack, &|line| {
                self.callbacks.log(line)
            })
        {
            self.callbacks
                .log(&format!("AV_MEDIA_ACK send failed on ch{channel_id}: {e}"));
        }
    }

    fn send_night_if_changed(&self, channel: &AaTlsChannel<TcpStream, TcpStream>) {
        let Some(night) = self.callbacks.night_mode() else {
            return;
        };
        {
            let mut guard = self
                .last_night_sent
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            if *guard == Some(night) {
                return;
            }
            *guard = Some(night);
        }
        self.send_night_sensor(channel, night);
    }

    fn send_night_sensor(&self, channel: &AaTlsChannel<TcpStream, TcpStream>, night: bool) {
        self.callbacks
            .log(&format!("TX SENSOR_EVENT night={night}"));
        let batch = ProtobufWriter::new()
            .message(10, &ProtobufWriter::new().bool(1, night).build())
            .build();
        if let Err(e) = channel.send_channel_specific(
            AaServiceDiscovery::CHANNEL_SENSOR as u8,
            AaFraming::MSG_SENSOR_EVENT,
            &batch,
            &|line| self.callbacks.log(line),
        ) {
            self.callbacks
                .log(&format!("SENSOR_EVENT send failed: {e}"));
        }
    }

    fn send_combined_parked_sensors(&self, channel: &AaTlsChannel<TcpStream, TcpStream>) {
        if !self.callbacks.bypass_driving_lock() {
            return;
        }
        let batch = build_combined_parked_sensor_batch();
        if let Err(e) = channel.send_channel_specific(
            AaServiceDiscovery::CHANNEL_SENSOR as u8,
            AaFraming::MSG_SENSOR_EVENT,
            &batch,
            &|line| self.callbacks.log(line),
        ) {
            self.callbacks
                .log(&format!("SENSOR_EVENT combined parked send failed: {e}"));
        }
    }

    fn handshake(
        &self,
        conn: &mut ClientConnection,
        stream: &mut TcpStream,
    ) -> Result<Vec<u8>, String> {
        let mut pending: Vec<u8> = Vec::new();
        let mut rounds = 0usize;

        while self.running.load(Ordering::SeqCst) && rounds < 120 {
            rounds += 1;
            while conn.wants_write() {
                let mut record = Vec::new();
                conn.write_tls(&mut record)
                    .map_err(|e| format!("tls write_tls: {e}"))?;
                if !record.is_empty() {
                    let msg = AaFraming::control_message(
                        AaFraming::MSG_ENCAPSULATED_SSL,
                        &record,
                        AaFraming::ENCRYPTION_PLAIN,
                    );
                    self.callbacks
                        .log(&format!("TX ENCAPSULATED_SSL ({}B)", record.len()));
                    let preview_len = record.len().min(64);
                    self.callbacks.log_bytes("TX", &record[..preview_len]);
                    stream
                        .write_all(&msg)
                        .and_then(|_| stream.flush())
                        .map_err(|e| format!("send encapsulated ssl: {e}"))?;
                }
            }
            if !conn.is_handshaking() {
                return Ok(pending);
            }
            if conn.wants_read() {
                loop {
                    if pending.is_empty() {
                        let rec = self.next_ssl_record(stream)?;
                        pending.extend_from_slice(&rec);
                    }
                    let n = {
                        let mut cursor = Cursor::new(&pending[..]);
                        conn.read_tls(&mut cursor)
                            .map_err(|e| format!("tls read_tls: {e}"))?
                    };
                    if n > 0 {
                        pending.drain(..n);
                    }
                    let state = conn
                        .process_new_packets()
                        .map_err(|e| format!("tls process_new_packets: {e}"))?;
                    let _ = state;
                    if !conn.wants_read() || !conn.is_handshaking() {
                        break;
                    }
                    if pending.is_empty() && conn.wants_write() {
                        break;
                    }
                }
            }
            if !conn.is_handshaking() {
                return Ok(pending);
            }
        }
        Err(format!("handshake did not complete in {rounds} rounds"))
    }

    fn next_ssl_record(&self, stream: &mut TcpStream) -> Result<Vec<u8>, String> {
        loop {
            let frame =
                AaFraming::read_frame(stream).map_err(|e| format!("handshake read: {e}"))?;
            let id = AaFraming::control_message_id(&frame.payload);
            if id == Some(AaFraming::MSG_ENCAPSULATED_SSL) && frame.payload.len() >= 2 {
                let record = frame.payload[2..].to_vec();
                self.callbacks
                    .log(&format!("RX ENCAPSULATED_SSL ({}B)", record.len()));
                return Ok(record);
            }
            self.callbacks.log(&format!(
                "skipping {} during handshake",
                AaFraming::control_message_name(id.map(i32::from).unwrap_or(-1))
            ));
        }
    }

    fn decode_discovery_request(&self, body: &[u8]) {
        let Ok(fields) = parse_fields(body) else {
            return;
        };
        for f in fields {
            match f.number {
                4 => self.callbacks.log(&format!("  label_text='{}'", f.utf8())),
                5 => self.callbacks.log(&format!("  device_name='{}'", f.utf8())),
                6 => self.callbacks.log(&format!(
                    "  phone_info ({}B)",
                    f.bytes.as_ref().map_or(0, Vec::len)
                )),
                1..=3 => self.callbacks.log(&format!(
                    "  icon field {} ({}B)",
                    f.number,
                    f.bytes.as_ref().map_or(0, Vec::len)
                )),
                _ => {}
            }
        }
    }
}

/// True if `nal` (one or more Annex-B NAL units) contains an IDR slice (type 5).
pub fn contains_idr(nal: &[u8]) -> bool {
    let mut i = 0usize;
    while i + 4 < nal.len() {
        if nal[i] == 0
            && nal[i + 1] == 0
            && (nal[i + 2] == 1 || (nal[i + 2] == 0 && nal[i + 3] == 1))
        {
            let header_at = if nal[i + 2] == 1 { i + 3 } else { i + 4 };
            if header_at < nal.len() && (nal[header_at] & 0x1F) == 5 {
                return true;
            }
            i = header_at;
        } else {
            i += 1;
        }
    }
    false
}

pub fn backoff_delay_ms(attempt: usize, max_delay_ms: u64) -> u64 {
    const SCHEDULE_MS: [u64; 4] = [250, 500, 1_000, 2_000];
    let idx = attempt.saturating_sub(1).min(SCHEDULE_MS.len() - 1);
    SCHEDULE_MS[idx].min(max_delay_ms.max(250))
}

pub fn encode_key_input_report(timestamp_us: u64, keycode: i32, down: bool) -> Vec<u8> {
    let key = ProtobufWriter::new()
        .int(1, keycode)
        .bool(2, down)
        .bool(3, false)
        .build();
    let key_event = ProtobufWriter::new().message(1, &key).build();
    ProtobufWriter::new()
        .varint(1, timestamp_us)
        .message(4, &key_event)
        .build()
}

pub fn build_combined_parked_sensor_batch() -> Vec<u8> {
    ProtobufWriter::new()
        .message(
            SENSOR_SPEED as u32,
            &ProtobufWriter::new().int(1, 0).build(),
        )
        .message(
            SENSOR_PARKING_BRAKE as u32,
            &ProtobufWriter::new().bool(1, true).build(),
        )
        .message(
            SENSOR_GEAR as u32,
            &ProtobufWriter::new().int(1, GEAR_PARK).build(),
        )
        .message(
            SENSOR_DRIVING_STATUS as u32,
            &ProtobufWriter::new()
                .int(1, DRIVING_STATUS_UNRESTRICTED)
                .build(),
        )
        .build()
}

pub fn build_parked_sensor_batch(sensor_type: i64) -> Option<Vec<u8>> {
    let reading = match sensor_type {
        SENSOR_DRIVING_STATUS => ProtobufWriter::new().int(1, DRIVING_STATUS_UNRESTRICTED),
        SENSOR_SPEED => ProtobufWriter::new().int(1, 0),
        SENSOR_PARKING_BRAKE => ProtobufWriter::new().bool(1, true),
        SENSOR_GEAR => ProtobufWriter::new().int(1, GEAR_PARK),
        _ => return None,
    }
    .build();
    Some(
        ProtobufWriter::new()
            .message(sensor_type as u32, &reading)
            .build(),
    )
}

fn resolve_socket_addr(host: &str, port: u16) -> io::Result<SocketAddr> {
    (host, port)
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| io::Error::new(io::ErrorKind::AddrNotAvailable, "no resolved address"))
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn now_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::{ServerConfig, ServerConnection};
    use std::io::BufReader;
    use std::net::TcpListener;

    struct SyncCallbacks {
        est_lock: Mutex<bool>,
        est_cv: Condvar,
        video_frames: Mutex<Vec<(i64, Vec<u8>)>>,
        audio_configs: Mutex<Vec<Vec<u8>>>,
        audio_frames: Mutex<Vec<Vec<u8>>>,
    }

    impl SyncCallbacks {
        fn new() -> Arc<Self> {
            Arc::new(Self {
                est_lock: Mutex::new(false),
                est_cv: Condvar::new(),
                video_frames: Mutex::new(Vec::new()),
                audio_configs: Mutex::new(Vec::new()),
                audio_frames: Mutex::new(Vec::new()),
            })
        }
    }

    impl AaSessionCallbacks for SyncCallbacks {
        fn log(&self, _line: &str) {}
        fn log_bytes(&self, _direction: &str, _bytes: &[u8]) {}
        fn verbose_logging(&self) -> bool {
            false
        }
        fn hex_preview(&self, _data: &[u8]) -> String {
            String::new()
        }
        fn night_mode(&self) -> Option<bool> {
            Some(false)
        }
        fn resolve_discovery_config(&self) -> ServiceDiscoveryConfig {
            ServiceDiscoveryConfig::default()
        }
        fn on_established(&self) {
            *self.est_lock.lock().unwrap() = true;
            self.est_cv.notify_all();
        }
        fn on_gave_up(&self) {}
        fn on_video_frame(&self, timestamp_us: i64, nal: &[u8]) {
            self.video_frames
                .lock()
                .unwrap()
                .push((timestamp_us, nal.to_vec()));
        }
        fn on_audio_codec_config(&self, csd0: &[u8]) {
            self.audio_configs.lock().unwrap().push(csd0.to_vec());
        }
        fn on_audio_frame(&self, frame: &[u8]) {
            self.audio_frames.lock().unwrap().push(frame.to_vec());
        }
        fn on_audio_stop(&self) {}
        fn on_mic_start(&self) {}
        fn on_mic_stop(&self) {}
    }

    #[test]
    fn contains_idr_detects_annex_b_nal_type_5() {
        assert!(contains_idr(&[0, 0, 0, 1, 0x65, 0x88]));
        assert!(contains_idr(&[0, 0, 1, 0x25, 0x00]));
        assert!(!contains_idr(&[0, 0, 0, 1, 0x41, 0x9A]));
    }

    #[test]
    fn loopback_version_tls_discovery_video_touch_shutdown() {
        let cert_pem = include_bytes!("../../../../app/src/main/assets/aa/headunit.crt");
        let key_pem = include_bytes!("../../../../app/src/main/assets/aa/headunit.key");
        let identity = AaIdentity::from_pem(cert_pem, key_pem, "test").unwrap();

        #[allow(deprecated)]
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let server_certs: Vec<_> = rustls_pemfile::certs(&mut BufReader::new(&cert_pem[..]))
            .collect::<Result<Vec<_>, _>>()
            .unwrap();
        let server_key = rustls_pemfile::private_key(&mut BufReader::new(&key_pem[..]))
            .unwrap()
            .unwrap();
        let server_signing_key = provider.key_provider.load_private_key(server_key).unwrap();
        let server_ck = Arc::new(rustls::sign::CertifiedKey::new(
            server_certs,
            server_signing_key,
        ));

        #[derive(Debug)]
        struct TestServerResolver(Arc<rustls::sign::CertifiedKey>);
        impl rustls::server::ResolvesServerCert for TestServerResolver {
            fn resolve(
                &self,
                _client_hello: rustls::server::ClientHello<'_>,
            ) -> Option<Arc<rustls::sign::CertifiedKey>> {
                Some(Arc::clone(&self.0))
            }
        }

        let server_cfg = Arc::new(
            ServerConfig::builder_with_provider(provider)
                .with_protocol_versions(&[&rustls::version::TLS12])
                .unwrap()
                .with_no_client_auth()
                .with_cert_resolver(Arc::new(TestServerResolver(server_ck))),
        );

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server_handle = std::thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            let _ = sock.set_nodelay(true);

            // 1. Read VERSION_REQUEST, send VERSION_RESPONSE 1.7 status=0
            let vreq = AaFraming::read_frame(&mut sock).unwrap();
            assert_eq!(
                Some(AaFraming::MSG_VERSION_REQUEST),
                AaFraming::control_message_id(&vreq.payload)
            );
            let vresp = AaFraming::control_message(
                AaFraming::MSG_VERSION_RESPONSE,
                &[0, 1, 0, 7, 0, 0],
                AaFraming::ENCRYPTION_PLAIN,
            );
            sock.write_all(&vresp).unwrap();
            sock.flush().unwrap();

            // 2. Drive TLS handshake inside MSG_ENCAPSULATED_SSL
            let mut srv = ServerConnection::new(server_cfg).unwrap();
            let mut pending = Vec::new();
            while srv.is_handshaking() {
                if srv.wants_read() {
                    if pending.is_empty() {
                        let f = AaFraming::read_frame(&mut sock).unwrap();
                        assert_eq!(
                            Some(AaFraming::MSG_ENCAPSULATED_SSL),
                            AaFraming::control_message_id(&f.payload)
                        );
                        pending.extend_from_slice(&f.payload[2..]);
                    }
                    let mut cur = Cursor::new(&pending[..]);
                    let n = srv.read_tls(&mut cur).unwrap();
                    pending.drain(..n);
                    srv.process_new_packets().unwrap();
                }
                while srv.wants_write() {
                    let mut rec = Vec::new();
                    srv.write_tls(&mut rec).unwrap();
                    if !rec.is_empty() {
                        let msg = AaFraming::control_message(
                            AaFraming::MSG_ENCAPSULATED_SSL,
                            &rec,
                            AaFraming::ENCRYPTION_PLAIN,
                        );
                        sock.write_all(&msg).unwrap();
                        sock.flush().unwrap();
                    }
                }
            }

            // 3. Expect AUTH_COMPLETE
            let auth = AaFraming::read_frame(&mut sock).unwrap();
            assert_eq!(
                Some(AaFraming::MSG_AUTH_COMPLETE),
                AaFraming::control_message_id(&auth.payload)
            );

            // Helper to send encrypted control/specific messages
            let send_enc =
                |srv: &mut ServerConnection, sock: &mut TcpStream, ch: u8, id: u16, body: &[u8]| {
                    let mut plain = Vec::with_capacity(2 + body.len());
                    plain.extend_from_slice(&id.to_be_bytes());
                    plain.extend_from_slice(body);
                    srv.writer().write_all(&plain).unwrap();
                    srv.writer().flush().unwrap();
                    let mut cipher = Vec::new();
                    while srv.wants_write() {
                        srv.write_tls(&mut cipher).unwrap();
                    }
                    let frame = AaFraming::frame(
                        ch,
                        AaFraming::FRAME_BULK,
                        AaFraming::ENCRYPTION_ENCRYPTED,
                        AaFraming::MESSAGE_SPECIFIC,
                        &cipher,
                        None,
                    );
                    sock.write_all(&frame).unwrap();
                    sock.flush().unwrap();
                };

            let recv_enc = |srv: &mut ServerConnection,
                            sock: &mut TcpStream,
                            pending: &mut Vec<u8>|
             -> (u8, Vec<u8>) {
                let f = AaFraming::read_frame(sock).unwrap();
                assert_eq!(AaFraming::ENCRYPTION_ENCRYPTED, f.encryption);
                pending.extend_from_slice(&f.payload);
                let mut out = Vec::new();
                while !pending.is_empty() {
                    let mut cur = Cursor::new(&pending[..]);
                    let n = srv.read_tls(&mut cur).unwrap();
                    pending.drain(..n);
                    let io_s = srv.process_new_packets().unwrap();
                    if io_s.plaintext_bytes_to_read() > 0 {
                        let mut buf = vec![0u8; io_s.plaintext_bytes_to_read()];
                        std::io::Read::read_exact(&mut srv.reader(), &mut buf).unwrap();
                        out.extend_from_slice(&buf);
                    }
                    if n == 0 {
                        break;
                    }
                }
                (f.channel_id, out)
            };

            // 4. Send SERVICE_DISCOVERY_REQUEST
            let req = ProtobufWriter::new().string(4, "TestPhone").build();
            send_enc(
                &mut srv,
                &mut sock,
                0,
                AaFraming::MSG_SERVICE_DISCOVERY_REQUEST,
                &req,
            );

            let (ch, resp_plain) = recv_enc(&mut srv, &mut sock, &mut pending);
            assert_eq!(0, ch);
            assert_eq!(
                Some(AaFraming::MSG_SERVICE_DISCOVERY_RESPONSE),
                AaFraming::control_message_id(&resp_plain)
            );

            // 5. Send VIDEO codec config & IDR frame, expect AV_MEDIA_ACK
            let sps = [0u8, 0, 0, 1, 0x67, 0x42];
            send_enc(
                &mut srv,
                &mut sock,
                3,
                AaFraming::MSG_MEDIA_CODEC_CONFIG,
                &sps,
            );
            let (ack_ch, ack_plain) = recv_enc(&mut srv, &mut sock, &mut pending);
            assert_eq!(3, ack_ch);
            assert_eq!(
                Some(AaFraming::MSG_AV_MEDIA_ACK),
                AaFraming::control_message_id(&ack_plain)
            );

            let mut video_data = 1234u64.to_be_bytes().to_vec();
            video_data.extend_from_slice(&[0, 0, 0, 1, 0x65, 0x88]);
            send_enc(
                &mut srv,
                &mut sock,
                3,
                AaFraming::MSG_MEDIA_DATA,
                &video_data,
            );
            let (ack_ch2, ack_plain2) = recv_enc(&mut srv, &mut sock, &mut pending);
            assert_eq!(3, ack_ch2);
            assert_eq!(
                Some(AaFraming::MSG_AV_MEDIA_ACK),
                AaFraming::control_message_id(&ack_plain2)
            );

            // 6. Send SHUTDOWN_REQUEST from phone so client stops cleanly without reconnect
            send_enc(
                &mut srv,
                &mut sock,
                0,
                AaFraming::MSG_SHUTDOWN_REQUEST,
                &ProtobufWriter::new().int(1, 0).build(),
            );
            let (_sd_ch, sd_plain) = recv_enc(&mut srv, &mut sock, &mut pending);
            assert_eq!(
                Some(AaFraming::MSG_SHUTDOWN_RESPONSE),
                AaFraming::control_message_id(&sd_plain)
            );
        });

        let cb = SyncCallbacks::new();
        let cfg = AaSessionConfig {
            host: "127.0.0.1".to_string(),
            port,
            max_attempts: 2,
            ..Default::default()
        };
        let session = AaSession::new(cfg, identity, cb.clone());
        assert!(session.start());

        // Wait for establishment
        let guard = cb.est_lock.lock().unwrap();
        let (guard, timeout) = cb
            .est_cv
            .wait_timeout_while(guard, Duration::from_secs(5), |ok| !*ok)
            .unwrap();
        assert!(!timeout.timed_out() && *guard);
        drop(guard);

        server_handle.join().unwrap();
        // Give media worker thread a brief moment to deliver the queued frames
        std::thread::sleep(Duration::from_millis(50));
        let frames = cb.video_frames.lock().unwrap();
        assert!(
            frames.len() >= 2,
            "expected codec config + IDR frame, got {}",
            frames.len()
        );
        assert_eq!(0, frames[0].0);
        assert_eq!(1234, frames[1].0);
        assert!(contains_idr(&frames[1].1));
    }

    #[test]
    fn parked_sensor_batch_encodes_unrestricted_parked_values() {
        let ds = parse_fields(&build_parked_sensor_batch(SENSOR_DRIVING_STATUS).unwrap()).unwrap();
        assert_eq!(13, ds[0].number);
        let ds_inner = parse_fields(ds[0].bytes.as_deref().unwrap()).unwrap();
        assert_eq!((1, 0), (ds_inner[0].number, ds_inner[0].varint));

        let spd = parse_fields(&build_parked_sensor_batch(SENSOR_SPEED).unwrap()).unwrap();
        assert_eq!(3, spd[0].number);
        let spd_inner = parse_fields(spd[0].bytes.as_deref().unwrap()).unwrap();
        assert_eq!((1, 0), (spd_inner[0].number, spd_inner[0].varint));

        let pb = parse_fields(&build_parked_sensor_batch(SENSOR_PARKING_BRAKE).unwrap()).unwrap();
        assert_eq!(7, pb[0].number);
        let pb_inner = parse_fields(pb[0].bytes.as_deref().unwrap()).unwrap();
        assert_eq!((1, 1), (pb_inner[0].number, pb_inner[0].varint));

        let gear = parse_fields(&build_parked_sensor_batch(SENSOR_GEAR).unwrap()).unwrap();
        assert_eq!(8, gear[0].number);
        let gear_inner = parse_fields(gear[0].bytes.as_deref().unwrap()).unwrap();
        assert_eq!(
            (1, GEAR_PARK as u64),
            (gear_inner[0].number, gear_inner[0].varint)
        );
        assert!(build_parked_sensor_batch(999).is_none());
    }

    #[test]
    fn combined_parked_batch_includes_all_four_sensors() {
        let batch = parse_fields(&build_combined_parked_sensor_batch()).unwrap();
        let nums: Vec<u32> = batch.iter().map(|f| f.number).collect();
        assert_eq!(vec![3, 7, 8, 13], nums);
        let ds = parse_fields(batch[3].bytes.as_deref().unwrap()).unwrap();
        assert_eq!((1, 0), (ds[0].number, ds[0].varint));
    }

    #[test]
    fn encode_key_input_report_sets_keycode_and_down_state() {
        let report = parse_fields(&encode_key_input_report(99_000, 4, true)).unwrap();
        assert_eq!((1, 99_000), (report[0].number, report[0].varint));
        assert_eq!(4, report[1].number);
        let key_ev = parse_fields(report[1].bytes.as_deref().unwrap()).unwrap();
        let key = parse_fields(key_ev[0].bytes.as_deref().unwrap()).unwrap();
        assert_eq!(
            vec![(1, 4u64), (2, 1u64), (3, 0u64)],
            key.iter().map(|f| (f.number, f.varint)).collect::<Vec<_>>()
        );
    }

    #[test]
    fn backoff_delay_ramps_from_250_to_cap() {
        assert_eq!(250, backoff_delay_ms(1, 2_000));
        assert_eq!(500, backoff_delay_ms(2, 2_000));
        assert_eq!(1_000, backoff_delay_ms(3, 2_000));
        assert_eq!(2_000, backoff_delay_ms(4, 2_000));
        assert_eq!(2_000, backoff_delay_ms(9, 2_000));
        assert_eq!(500, backoff_delay_ms(4, 500));
    }

    #[test]
    fn handshake_timeout_defaults_differentiate_loopback_and_relay() {
        let cert_pem = include_bytes!("../../../../app/src/main/assets/aa/headunit.crt");
        let key_pem = include_bytes!("../../../../app/src/main/assets/aa/headunit.key");
        let id = AaIdentity::from_pem(cert_pem, key_pem, "test").unwrap();

        let local = AaSession::new(AaSessionConfig::default(), id.clone(), SyncCallbacks::new());
        assert_eq!(
            LOOPBACK_HANDSHAKE_TIMEOUT_MS,
            local.effective_handshake_timeout_ms()
        );

        let relay = AaSession::new(
            AaSessionConfig {
                host: "192.168.43.1".to_string(),
                relay_pin: Some("1234".to_string()),
                ..Default::default()
            },
            id.clone(),
            SyncCallbacks::new(),
        );
        assert_eq!(
            RELAY_HANDSHAKE_TIMEOUT_MS,
            relay.effective_handshake_timeout_ms()
        );

        let explicit = AaSession::new(
            AaSessionConfig {
                handshake_timeout_ms: 450,
                ..Default::default()
            },
            id,
            SyncCallbacks::new(),
        );
        assert_eq!(450, explicit.effective_handshake_timeout_ms());
    }

    #[test]
    fn wedged_silent_server_triggers_on_server_unresponsive_fast() {
        use std::sync::atomic::AtomicUsize;

        struct WedgedCallbacks {
            unresponsive: (Mutex<bool>, Condvar),
            gave_up: AtomicBool,
        }
        impl AaSessionCallbacks for WedgedCallbacks {
            fn log(&self, _line: &str) {}
            fn log_bytes(&self, _direction: &str, _bytes: &[u8]) {}
            fn verbose_logging(&self) -> bool {
                false
            }
            fn hex_preview(&self, _data: &[u8]) -> String {
                String::new()
            }
            fn night_mode(&self) -> Option<bool> {
                None
            }
            fn resolve_discovery_config(&self) -> ServiceDiscoveryConfig {
                ServiceDiscoveryConfig::default()
            }
            fn on_established(&self) {}
            fn on_gave_up(&self) {
                self.gave_up.store(true, Ordering::SeqCst);
            }
            fn on_server_unresponsive(&self) {
                let (lock, cv) = &self.unresponsive;
                *lock.lock().unwrap() = true;
                cv.notify_all();
            }
            fn on_video_frame(&self, _timestamp_us: i64, _nal: &[u8]) {}
            fn on_audio_codec_config(&self, _csd0: &[u8]) {}
            fn on_audio_frame(&self, _frame: &[u8]) {}
            fn on_audio_stop(&self) {}
            fn on_mic_start(&self) {}
            fn on_mic_stop(&self) {}
        }

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let accepted = Arc::new(AtomicUsize::new(0));
        let stop_srv = Arc::new(AtomicBool::new(false));
        let acc_clone = Arc::clone(&accepted);
        let stop_clone = Arc::clone(&stop_srv);
        listener.set_nonblocking(true).unwrap();

        // Mock wedged Android Auto server: accepts TCP and holds sockets open sending 0 bytes.
        let srv_thread = std::thread::spawn(move || {
            let mut held = Vec::new();
            while !stop_clone.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((sock, _)) => {
                        acc_clone.fetch_add(1, Ordering::SeqCst);
                        held.push(sock);
                    }
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(10));
                    }
                    Err(_) => break,
                }
            }
            drop(held);
        });

        let cert_pem = include_bytes!("../../../../app/src/main/assets/aa/headunit.crt");
        let key_pem = include_bytes!("../../../../app/src/main/assets/aa/headunit.key");
        let id = AaIdentity::from_pem(cert_pem, key_pem, "test").unwrap();
        let cb = Arc::new(WedgedCallbacks {
            unresponsive: (Mutex::new(false), Condvar::new()),
            gave_up: AtomicBool::new(false),
        });
        let cfg = AaSessionConfig {
            host: "127.0.0.1".to_string(),
            port,
            handshake_timeout_ms: 200,
            read_timeout_ms: 15_000,
            max_attempts: 8,
            retry_delay_ms: 250,
            ..Default::default()
        };
        let started = std::time::Instant::now();
        let session = AaSession::new(cfg, id, cb.clone());
        assert!(session.start());

        let (lock, cv) = &cb.unresponsive;
        let guard = lock.lock().unwrap();
        let (guard, timeout) = cv
            .wait_timeout_while(guard, Duration::from_secs(4), |fired| !*fired)
            .unwrap();
        let elapsed = started.elapsed();
        stop_srv.store(true, Ordering::SeqCst);
        let _ = srv_thread.join();

        assert!(
            !timeout.timed_out() && *guard,
            "expected fast on_server_unresponsive callback on wedged silent server"
        );
        assert!(
            elapsed < Duration::from_secs(3),
            "should trigger in ~650ms, not hang 120s (took {elapsed:?})"
        );
        assert_eq!(
            UNRESPONSIVE_VERSION_TIMEOUT_STREAK,
            accepted.load(Ordering::SeqCst),
            "must bail out after exactly 2 silent version timeouts"
        );
        assert!(
            !cb.gave_up.load(Ordering::SeqCst),
            "on_gave_up must not double-fire when on_server_unresponsive handles recovery"
        );
    }
}
