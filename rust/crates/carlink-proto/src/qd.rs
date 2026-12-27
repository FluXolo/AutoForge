//! QDLink (Neusoft) `5A5A` and `!BIN`/`A6A6` protocols (`QdTransport.kt`).

use std::collections::VecDeque;
use std::io::{Read, Write};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

use crate::mirror::{
    BytesLogger, CaptureConfig, MirrorHost, MirrorStream, TouchPoint, ACTION_DOWN, ACTION_MOVE,
    ACTION_UP, KEYCODE_MEDIA_NEXT, KEYCODE_MEDIA_PLAY_PAUSE, KEYCODE_MEDIA_PREVIOUS,
};
use crate::socket_transport::CarTransport;

#[derive(Debug, Clone)]
pub struct PhoneDisplayInfo {
    pub width_px: i32,
    pub height_px: i32,
    pub sdk_int: i32,
    pub manufacturer: String,
    pub model: String,
}

impl Default for PhoneDisplayInfo {
    fn default() -> Self {
        Self {
            width_px: 1080,
            height_px: 2400,
            sdk_int: 34,
            manufacturer: "Android".to_string(),
            model: "Android".to_string(),
        }
    }
}

pub struct QdFrames;

impl QdFrames {
    pub const CHUNK: usize = 512;
    pub const HEADER: usize = 16;
    pub const MAGIC: i32 = 0x3541_3541; // "5A5A"
    pub const TYPE_CMD: u8 = 0;
    pub const TYPE_VIDEO: u8 = 1;
    pub const TYPE_TOUCH: u8 = 2;
    pub const TYPE_APP: u8 = 13;
    pub const FORMAT_JSON: u8 = 1;
    pub const FORMAT_H264: u8 = 2;

    pub fn frame(msg_type: u8, payload_format: u8, payload: &[u8], ext: &[u8]) -> Vec<u8> {
        Self::frame_with_padding(msg_type, payload_format, payload, ext, true)
    }

    pub fn frame_with_padding(
        msg_type: u8,
        payload_format: u8,
        payload: &[u8],
        ext: &[u8],
        pad_512: bool,
    ) -> Vec<u8> {
        let total = Self::HEADER + ext.len() + payload.len();
        let len = if pad_512 {
            total.div_ceil(Self::CHUNK) * Self::CHUNK
        } else {
            total
        };
        let mut out = vec![0u8; len];
        out[0..4].copy_from_slice(&Self::MAGIC.to_be_bytes());
        out[4..8].copy_from_slice(&(total as i32).to_be_bytes());
        out[8..10].copy_from_slice(&(ext.len() as i16).to_be_bytes());
        out[10] = msg_type;
        out[13] = payload_format;
        out[16..16 + ext.len()].copy_from_slice(ext);
        out[16 + ext.len()..total].copy_from_slice(payload);
        out
    }

    pub fn json(msg_type: u8, text: &str) -> Vec<u8> {
        Self::json_with_padding(msg_type, text, true)
    }

    pub fn json_with_padding(msg_type: u8, text: &str, pad_512: bool) -> Vec<u8> {
        Self::frame_with_padding(msg_type, Self::FORMAT_JSON, text.as_bytes(), &[], pad_512)
    }

    pub fn video_ext(
        w: i32,
        h: i32,
        encoding_type: i32,
        fps: i32,
        bit_rate: i32,
        interval: i32,
    ) -> [u8; 32] {
        let mut out = [0u8; 32];
        out[0..2].copy_from_slice(&32i16.to_be_bytes());
        out[2] = 1;
        out[4..8].copy_from_slice(&w.to_be_bytes());
        out[8..12].copy_from_slice(&h.to_be_bytes());
        out[12..14].copy_from_slice(&90i16.to_be_bytes());
        out[14] = 1;
        out[15] = encoding_type as u8;
        out[16..20].copy_from_slice(&fps.to_be_bytes());
        out[20..24].copy_from_slice(&bit_rate.to_be_bytes());
        out[24..28].copy_from_slice(&interval.to_be_bytes());
        out[28] = 1;
        out
    }

    pub fn app_status(sdk: i32) -> Vec<u8> {
        let mut out = vec![0u8; Self::CHUNK];
        out[0..4].copy_from_slice(b"!BIN");
        put_be_i32(&mut out, 4, 0);
        put_be_i32(&mut out, 8, 512);
        put_be_i32(&mut out, 12, 512);
        put_be_i32(&mut out, 16, 64);
        put_be_i32(&mut out, 20, 128);
        put_be_i32(&mut out, 24, 128);
        put_be_i32(&mut out, 28, 2);
        for i in 0..32 {
            out[32 + i] = (i + 32) as u8;
        }
        put_be_i32(&mut out, 64, 0);
        put_be_i32(&mut out, 68, 1);
        put_be_i32(&mut out, 72, 1);
        put_be_i32(&mut out, 76, sdk);
        put_be_i32(&mut out, 80, 2);
        out
    }

    pub fn nal_type(au: &[u8]) -> i32 {
        let i = if au.len() > 3 && au[2] == 1 { 3 } else { 4 };
        if au.len() > i {
            (au[i] & 0x1F) as i32
        } else {
            -1
        }
    }
}

pub struct QdBin;

impl QdBin {
    pub const SIZE: usize = 512;
    pub const TYPE_CMD: i32 = 0;
    pub const TYPE_SCREEN: i32 = 1;
    pub const TYPE_HU: i32 = 3;
    pub const TYPE_TOUCH: i32 = 10;
    pub const TYPE_SPEECH: i32 = 12;
    pub const CMD_VERSION: i32 = 3;
    pub const CMD_LAND_MODE: i32 = 5;
    pub const CMD_HEARTBEAT: i32 = 10;
    pub const CMD_PLAY_STATUS: i32 = 12;
    pub const CMD_UPGRADE: i32 = 13;
    pub const CMD_CAPTURE_SUPPORT: i32 = 16;
    pub const CMD_KEY_FRAME: i32 = 17;
    pub const ACTION_ENCODER_ARGS: i32 = 18;
    pub const INT_1: &'static str = r#"{"D":0,"T":"i","V":1}"#;
    const APP: &'static str = "QDRIVE_ASSISTANT";

    pub fn is_bin(b: &[u8], off: usize) -> bool {
        b.len().saturating_sub(off) >= 4 && &b[off..off + 4] == b"!BIN"
    }

    pub fn extra_length(block: &[u8]) -> i32 {
        if block.len() < 32 {
            return 0;
        }
        match get_be_i32(block, 4) {
            Self::TYPE_HU => {
                if get_be_i32(block, 28) == 1 {
                    get_be_i32(block, 8) - get_be_i32(block, 12)
                } else {
                    0
                }
            }
            Self::TYPE_SPEECH => get_be_i32(block, 8) - Self::SIZE as i32,
            _ => 0,
        }
    }

    pub fn block(block_type: i32, action: i32, request_size: i32, response_size: i32) -> Vec<u8> {
        let mut out = vec![0u8; Self::SIZE];
        out[0..4].copy_from_slice(b"!BIN");
        put_be_i32(&mut out, 4, block_type);
        put_be_i32(&mut out, 8, Self::SIZE as i32);
        put_be_i32(&mut out, 12, Self::SIZE as i32);
        put_be_i32(&mut out, 16, 64);
        put_be_i32(&mut out, 20, request_size);
        put_be_i32(&mut out, 24, response_size);
        put_be_i32(&mut out, 28, action);
        for i in 0..32 {
            out[32 + i] = (i + 32) as u8;
        }
        out
    }

    pub fn reply(request: &[u8], keep: usize) -> Vec<u8> {
        let mut out = vec![0u8; Self::SIZE];
        let copy_n = keep.min(request.len()).min(Self::SIZE);
        out[..copy_n].copy_from_slice(&request[..copy_n]);
        out
    }

    pub fn upgrade() -> Vec<u8> {
        let mut out = Self::block(Self::TYPE_CMD, 2, 128, 128);
        put_be_i32(&mut out, 68, Self::CMD_UPGRADE);
        put_be_i32(&mut out, 72, 5);
        out
    }

    pub fn speech() -> Vec<u8> {
        let mut out = Self::block(Self::TYPE_SPEECH, 0, 16, 16);
        put_be_i32(&mut out, 64, 1);
        put_be_i32(&mut out, 68, 16000);
        put_be_i32(&mut out, 72, 1);
        put_be_i32(&mut out, 76, 16);
        out
    }

    pub fn hu_msg(text: &[u8]) -> Vec<u8> {
        let total = Self::SIZE + text.len().div_ceil(Self::SIZE) * Self::SIZE;
        let mut hdr = Self::block(Self::TYPE_HU, 2, 64, 0);
        put_be_i32(&mut hdr, 8, total as i32);
        put_be_i32(&mut hdr, 64, text.len() as i32);
        let mut out = vec![0u8; total];
        out[..Self::SIZE].copy_from_slice(&hdr);
        out[Self::SIZE..Self::SIZE + text.len()].copy_from_slice(text);
        out
    }

    pub fn a6a6(logic: &str, args: &[&str]) -> Vec<u8> {
        let mut body = format!(
            "{:02x}{}{:02x}{}{:02x}",
            Self::APP.len(),
            Self::APP,
            logic.len(),
            logic,
            args.len()
        );
        for a in args {
            body.push_str(&format!("{:08x}{}", a.len(), a));
        }
        let total_len = 14 + body.len() + 4;
        let text = format!("A6A600{:08x}{body}", total_len);
        let crc = Self::crc16(text.as_bytes());
        format!("{text}{crc:04x}").into_bytes()
    }

    pub fn logic_id(p: &[u8]) -> Option<String> {
        let s: String = p.iter().map(|&b| b as char).collect();
        if !s.starts_with("A6A6") || s.len() < 16 {
            return None;
        }
        let app_len = usize::from_str_radix(&s[14..16], 16).ok()?;
        let i = 16 + app_len;
        if s.len() < i + 2 {
            return None;
        }
        let logic_len = usize::from_str_radix(&s[i..i + 2], 16).ok()?;
        if s.len() < i + 2 + logic_len {
            return None;
        }
        Some(s[i + 2..i + 2 + logic_len].to_string())
    }

    pub fn crc16(b: &[u8]) -> u16 {
        let mut crc: u16 = 0;
        for &x in b {
            crc ^= (x as u16) << 8;
            for _ in 0..8 {
                if (crc & 0x8000) != 0 {
                    crc = (crc << 1) ^ 0x1021;
                } else {
                    crc <<= 1;
                }
            }
        }
        crc
    }
}

pub struct QdReader {
    buf: Vec<u8>,
}

impl Default for QdReader {
    fn default() -> Self {
        Self::new()
    }
}

impl QdReader {
    const MAX_FRAME: usize = 4 * 1024 * 1024;

    pub fn new() -> Self {
        Self { buf: Vec::new() }
    }

    pub fn feed<FF, FB, FJ>(
        &mut self,
        data: &[u8],
        mut on_frame: FF,
        mut on_bin: FB,
        mut on_junk: FJ,
    ) where
        FF: FnMut(u8, u8, &[u8]),
        FB: FnMut(&[u8], &[u8]),
        FJ: FnMut(&[u8]),
    {
        self.buf.extend_from_slice(data);
        loop {
            let mut start = 0usize;
            while start < self.buf.len() && self.buf[start] == 0 {
                start += 1;
            }
            let Some(magic) = self.index_of_magic(start) else {
                if start < self.buf.len() {
                    on_junk(&self.buf[start..]);
                }
                self.buf.clear();
                return;
            };
            if magic > start {
                on_junk(&self.buf[start..magic]);
            }
            self.buf.drain(..magic);

            if QdBin::is_bin(&self.buf, 0) {
                if self.buf.len() < QdBin::SIZE {
                    return;
                }
                let extra = QdBin::extra_length(&self.buf);
                if extra < 0 || (extra as usize) > Self::MAX_FRAME {
                    let junk_len = QdFrames::HEADER.min(self.buf.len());
                    on_junk(&self.buf[..junk_len]);
                    self.buf.drain(..4);
                    continue;
                }
                let extra_u = extra as usize;
                if self.buf.len() < QdBin::SIZE + extra_u {
                    return;
                }
                let block = self.buf[..QdBin::SIZE].to_vec();
                let ext = self.buf[QdBin::SIZE..QdBin::SIZE + extra_u].to_vec();
                self.buf.drain(..QdBin::SIZE + extra_u);
                on_bin(&block, &ext);
                continue;
            }

            if self.buf.len() < QdFrames::HEADER {
                return;
            }
            let total = get_be_i32(&self.buf, 4);
            let ext = u16::from_be_bytes([self.buf[8], self.buf[9]]) as usize;
            if total < (QdFrames::HEADER + ext) as i32 || (total as usize) > Self::MAX_FRAME {
                let junk_len = QdFrames::HEADER.min(self.buf.len());
                on_junk(&self.buf[..junk_len]);
                self.buf.drain(..4);
                continue;
            }
            let total_u = total as usize;
            if self.buf.len() < total_u {
                return;
            }
            let msg_type = self.buf[10];
            let payload_format = self.buf[13];
            let payload = self.buf[QdFrames::HEADER + ext..total_u].to_vec();
            self.buf.drain(..total_u);
            on_frame(msg_type, payload_format, &payload);
        }
    }

    fn index_of_magic(&self, from: usize) -> Option<usize> {
        if self.buf.len() < from + 4 {
            return None;
        }
        for i in from..=self.buf.len() - 4 {
            if &self.buf[i..i + 4] == b"5A5A" || QdBin::is_bin(&self.buf, i) {
                return Some(i);
            }
        }
        None
    }
}

#[derive(Clone)]
struct QdLastCapture {
    screen: Vec<u8>,
    fps: i32,
    bit_rate: i32,
    interval: i32,
}

static LAST_CAPTURE: Mutex<Option<QdLastCapture>> = Mutex::new(None);

#[derive(Clone)]
struct QdQueued {
    bytes: Vec<u8>,
    video: bool,
    at: Instant,
}

struct QdQueue {
    items: VecDeque<QdQueued>,
    backlog_bytes: usize,
}

struct QdState {
    car_info: bool,
    json: bool,
    app_status_resends: usize,
    app_status_at_ms: i64,
    whitelist: bool,
    whitelist_wanted: bool,
    car_w: i32,
    car_h: i32,
    encoding_type: i32,
    fps: i32,
    bit_rate: i32,
    interval: i32,
    configured: bool,
    video_args_at_ms: i64,
    streaming: bool,
    bin: bool,
    bin_screen: Option<Vec<u8>>,
    bin_heartbeats: usize,
    bin_other: usize,
    touches: usize,
    frames_sent: u64,
    video_bytes: u64,
    parameter_sets: Option<Vec<u8>>,
    sps_needed: bool,
    waiting_for_key: bool,
    json_heartbeats_rx: usize,
}

struct QdVideoStream {
    transport: std::sync::Weak<QdTransport>,
}

impl MirrorStream for QdVideoStream {
    fn local_id(&self) -> i32 {
        0
    }

    fn is_closed(&self) -> bool {
        self.transport
            .upgrade()
            .is_none_or(|t| t.closed.load(Ordering::SeqCst))
    }

    fn write(&self, data: &[u8]) {
        if let Some(t) = self.transport.upgrade() {
            t.write_video_aus(data);
        }
    }

    fn backlog_age_ms(&self) -> i64 {
        let Some(t) = self.transport.upgrade() else {
            return 0;
        };
        let q = t.queue.lock().unwrap_or_else(|e| e.into_inner());
        q.items
            .iter()
            .find(|i| i.video)
            .map_or(0, |i| i.at.elapsed().as_millis() as i64)
    }

    fn clear_backlog(&self) {
        let Some(t) = self.transport.upgrade() else {
            return;
        };
        let mut q = t.queue.lock().unwrap_or_else(|e| e.into_inner());
        q.items.retain(|item| !item.video);
        q.backlog_bytes = q.items.iter().map(|i| i.bytes.len()).sum();
        drop(q);
        let mut s = t.state.lock().unwrap_or_else(|e| e.into_inner());
        s.sps_needed = true;
        s.waiting_for_key = true;
    }
}

pub struct QdTransport {
    closed: AtomicBool,
    pad_512: bool,
    started_at_ms: i64,
    last_read_at_ms: AtomicI64,
    reads: AtomicUsize,
    write_since_ms: AtomicI64,
    last_key_req_ms: AtomicI64,
    queue: Mutex<QdQueue>,
    queue_cv: Condvar,
    state: Mutex<QdState>,
    display: PhoneDisplayInfo,
    host: Arc<dyn MirrorHost>,
    log: Arc<dyn Fn(&str) + Send + Sync>,
    log_bytes: BytesLogger,
    on_closed: Box<dyn Fn(&str) + Send + Sync>,
    on_close_io: Mutex<Option<Box<dyn FnOnce() + Send>>>,
    writer: Mutex<Option<Box<dyn Write + Send>>>,
    reader: Mutex<Option<Box<dyn Read + Send>>>,
}

impl QdTransport {
    pub const MANUFACTURER: &'static str = "Neusoft";
    const QDLINK_VERSION: &'static str = "1.9.8";
    const RAW_READS_LOGGED: usize = 12;
    const TOUCHES_LOGGED: usize = 200;
    const SILENCE_MS: i64 = 5_000;
    const WHITELIST_ON: &'static str =
        r#"{"AppID":"Mirror","FunctionID":"WhitelistAppOn","Para":{"WhitelistAppOn":1}}"#;
    const CONSENT_MS: u64 = 2_500;
    const PLAY_WAIT_MS: i64 = 2_000;
    const APP_STATUS_RESENDS: usize = 3;
    const APP_STATUS_GAP_MS: i64 = 2_500;
    const SILENT_CLOSE_MS: i64 = 15_000;
    const STUCK_CLOSE_MS: i64 = 10_000;
    const STUCK_TALKING_CLOSE_MS: i64 = 20_000;
    const CAR_TALKING_MS: i64 = 5_000;
    const HANDSHAKE_MS: i64 = 12_000;
    const KEY_REQ_COOLDOWN_MS: i64 = 1_500;
    const MAX_QUEUED_VIDEO_FRAMES: usize = 8;

    pub fn new(
        reader: Option<Box<dyn Read + Send>>,
        writer: Option<Box<dyn Write + Send>>,
        display: PhoneDisplayInfo,
        host: Arc<dyn MirrorHost>,
        log: Arc<dyn Fn(&str) + Send + Sync>,
        log_bytes: BytesLogger,
        on_closed: Box<dyn Fn(&str) + Send + Sync>,
    ) -> Arc<Self> {
        Self::new_with_padding(
            reader, writer, display, host, log, log_bytes, on_closed, true,
        )
    }

    pub fn new_wifi(
        reader: Option<Box<dyn Read + Send>>,
        writer: Option<Box<dyn Write + Send>>,
        display: PhoneDisplayInfo,
        host: Arc<dyn MirrorHost>,
        log: Arc<dyn Fn(&str) + Send + Sync>,
        log_bytes: BytesLogger,
        on_closed: Box<dyn Fn(&str) + Send + Sync>,
    ) -> Arc<Self> {
        Self::new_with_padding(
            reader, writer, display, host, log, log_bytes, on_closed, false,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn new_with_padding(
        reader: Option<Box<dyn Read + Send>>,
        writer: Option<Box<dyn Write + Send>>,
        display: PhoneDisplayInfo,
        host: Arc<dyn MirrorHost>,
        log: Arc<dyn Fn(&str) + Send + Sync>,
        log_bytes: BytesLogger,
        on_closed: Box<dyn Fn(&str) + Send + Sync>,
        pad_512: bool,
    ) -> Arc<Self> {
        let now = now_millis();
        Arc::new(Self {
            closed: AtomicBool::new(false),
            pad_512,
            started_at_ms: now,
            last_read_at_ms: AtomicI64::new(now),
            reads: AtomicUsize::new(0),
            write_since_ms: AtomicI64::new(0),
            last_key_req_ms: AtomicI64::new(0),
            queue: Mutex::new(QdQueue {
                items: VecDeque::new(),
                backlog_bytes: 0,
            }),
            queue_cv: Condvar::new(),
            state: Mutex::new(QdState {
                car_info: false,
                json: false,
                app_status_resends: 0,
                app_status_at_ms: now,
                whitelist: false,
                whitelist_wanted: false,
                car_w: 800,
                car_h: 480,
                encoding_type: 3,
                fps: 0,
                bit_rate: 0,
                interval: 0,
                configured: false,
                video_args_at_ms: 0,
                streaming: false,
                bin: false,
                bin_screen: None,
                bin_heartbeats: 0,
                bin_other: 0,
                touches: 0,
                frames_sent: 0,
                video_bytes: 0,
                parameter_sets: None,
                sps_needed: true,
                waiting_for_key: false,
                json_heartbeats_rx: 0,
            }),
            display,
            host,
            log,
            log_bytes,
            on_closed,
            on_close_io: Mutex::new(None),
            writer: Mutex::new(writer),
            reader: Mutex::new(reader),
        })
    }

    pub fn set_close_io_hook(&self, hook: Box<dyn FnOnce() + Send>) {
        *self.on_close_io.lock().unwrap_or_else(|e| e.into_inner()) = Some(hook);
    }

    pub fn start(self: &Arc<Self>) {
        let me_w = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("QDLink-writer".to_string())
            .spawn(move || me_w.write_loop());

        (self.log)("QD TX: AppStatus (!BIN)");
        self.enqueue(QdFrames::app_status(self.display.sdk_int), false);

        let me_r = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("QDLink-reader".to_string())
            .spawn(move || me_r.read_loop());

        let me_t = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("QDLink-timer".to_string())
            .spawn(move || me_t.timer_loop());
    }

    fn enqueue(&self, frame: Vec<u8>, video: bool) {
        self.enqueue_video(frame, video, false);
    }

    fn enqueue_video(&self, frame: Vec<u8>, video: bool, is_key_or_config: bool) {
        if self.closed.load(Ordering::SeqCst) {
            return;
        }
        let mut dropped_video = false;
        {
            let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
            if video {
                // Keep video queue bounded to 8 items (~100ms headroom including SPS+IDR pairs).
                // On overflow, flush stale video frames cleanly (preserving all control frames)
                // and wait for a fresh SPS/PPS+IDR so the car decoder never gets corrupted P-frames.
                let video_count = q.items.iter().filter(|i| i.video).count();
                if video_count >= Self::MAX_QUEUED_VIDEO_FRAMES {
                    if !is_key_or_config {
                        q.items.retain(|item| !item.video);
                        q.backlog_bytes = q.items.iter().map(|i| i.bytes.len()).sum();
                        dropped_video = true;
                    } else {
                        // Incoming key/config frame: drop all stale frames before it and keep this one.
                        q.items.retain(|item| !item.video);
                        q.backlog_bytes = q.items.iter().map(|i| i.bytes.len()).sum();
                        dropped_video = true;
                        q.backlog_bytes += frame.len();
                        q.items.push_back(QdQueued {
                            bytes: frame,
                            video: true,
                            at: Instant::now(),
                        });
                        self.queue_cv.notify_one();
                    }
                } else {
                    q.backlog_bytes += frame.len();
                    q.items.push_back(QdQueued {
                        bytes: frame,
                        video: true,
                        at: Instant::now(),
                    });
                    self.queue_cv.notify_one();
                }
            } else {
                // Priority lane: insert control frames (HEARTBEAT, WHITELIST_ON, VIDEO_CTRL, BT_RESULT)
                // ahead of all queued video frames (preserving FIFO among control frames) so car
                // heartbeats are never starved during a video burst.
                q.backlog_bytes += frame.len();
                let insert_at = q
                    .items
                    .iter()
                    .position(|i| i.video)
                    .unwrap_or(q.items.len());
                q.items.insert(
                    insert_at,
                    QdQueued {
                        bytes: frame,
                        video: false,
                        at: Instant::now(),
                    },
                );
                self.queue_cv.notify_one();
            }
        }
        if dropped_video {
            {
                let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                s.sps_needed = true;
                if !is_key_or_config {
                    s.waiting_for_key = true;
                }
            }
            if !is_key_or_config {
                let now = now_millis();
                let prev = self.last_key_req_ms.load(Ordering::SeqCst);
                if now.saturating_sub(prev) >= Self::KEY_REQ_COOLDOWN_MS
                    && self
                        .last_key_req_ms
                        .compare_exchange(prev, now, Ordering::SeqCst, Ordering::SeqCst)
                        .is_ok()
                {
                    self.host.on_start_video();
                }
            }
        }
    }

    fn send_json(&self, msg_type: u8, text: &str, log_line: bool) {
        if log_line {
            (self.log)(&format!("QD TX: {text}"));
        }
        self.enqueue(
            QdFrames::json_with_padding(msg_type, text, self.pad_512),
            false,
        );
    }

    fn send_cmd(&self, name: &str, para: Option<Value>) {
        let obj = match para {
            Some(p) => json!({"CMD": name, "PARA": p}),
            None => json!({"CMD": name}),
        };
        self.send_json(QdFrames::TYPE_CMD, &obj.to_string(), true);
    }

    fn write_loop(&self) {
        let mut writer_opt = self.writer.lock().unwrap_or_else(|e| e.into_inner()).take();
        let Some(ref mut writer) = writer_opt else {
            return;
        };
        while !self.closed.load(Ordering::SeqCst) {
            let item = {
                let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
                while q.items.is_empty() && !self.closed.load(Ordering::SeqCst) {
                    let (guard, _) = self
                        .queue_cv
                        .wait_timeout(q, Duration::from_millis(250))
                        .unwrap_or_else(|e| e.into_inner());
                    q = guard;
                }
                if self.closed.load(Ordering::SeqCst) {
                    break;
                }
                let popped = q.items.pop_front();
                if popped.is_some() {
                    // Mark in-flight under the queue lock so `stop()` cannot observe an empty
                    // queue + zero write_since_ms before `writer.write_all()` begins.
                    self.write_since_ms.store(now_millis(), Ordering::SeqCst);
                }
                popped
            };
            let Some(item) = item else {
                continue;
            };
            let res = writer.write_all(&item.bytes).and_then(|_| writer.flush());
            self.write_since_ms.store(0, Ordering::SeqCst);
            {
                let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
                q.backlog_bytes = q.backlog_bytes.saturating_sub(item.bytes.len());
            }
            if let Err(e) = res {
                self.stop(&format!("write failed: {e}"));
                return;
            }
        }
    }

    fn read_loop(self: &Arc<Self>) {
        let mut reader_opt = self.reader.lock().unwrap_or_else(|e| e.into_inner()).take();
        let Some(ref mut reader) = reader_opt else {
            return;
        };
        let mut buf = [0u8; QdFrames::CHUNK];
        let mut qd_reader = QdReader::new();
        while !self.closed.load(Ordering::SeqCst) {
            match reader.read(&mut buf) {
                Ok(0) => {
                    self.stop("read failed: end of stream");
                    return;
                }
                Ok(n) => {
                    self.last_read_at_ms.store(now_millis(), Ordering::SeqCst);
                    let r = self.reads.fetch_add(1, Ordering::SeqCst) + 1;
                    if r <= Self::RAW_READS_LOGGED {
                        (self.log_bytes)(&format!("QD RX raw #{r}"), &buf[..n]);
                    }
                    let me = Arc::clone(self);
                    let log_bytes = Arc::clone(&self.log_bytes);
                    qd_reader.feed(
                        &buf[..n],
                        |msg_type, fmt, payload| me.handle_5a5a_frame(msg_type, fmt, payload),
                        |block, extra| me.handle_bin_block(block, extra),
                        |junk| {
                            let len = junk.len().min(64);
                            log_bytes("QD RX junk", &junk[..len]);
                        },
                    );
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::Interrupted => {
                    continue;
                }
                Err(e) => {
                    self.stop(&format!("read failed: {e}"));
                    return;
                }
            }
        }
    }

    fn timer_loop(self: &Arc<Self>) {
        let mut tick = 0usize;
        let mut silent = false;
        while !self.closed.load(Ordering::SeqCst) {
            for _ in 0..10 {
                std::thread::sleep(Duration::from_millis(100));
                if self.closed.load(Ordering::SeqCst) {
                    return;
                }
            }
            tick += 1;
            let (is_bin, whitelist, streaming, args_at, car_info, frames_sent, video_bytes) = {
                let s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                (
                    s.bin,
                    s.whitelist,
                    s.streaming,
                    s.video_args_at_ms,
                    s.car_info,
                    s.frames_sent,
                    s.video_bytes,
                )
            };
            if tick % 3 == 1 && !is_bin {
                self.send_json(QdFrames::TYPE_CMD, r#"{"CMD":"HEARTBEAT"}"#, tick == 1);
            }
            if whitelist {
                if is_bin {
                    self.send_hu("LEGAL_APP_ON", &[QdBin::INT_1], false);
                } else {
                    self.send_json(QdFrames::TYPE_APP, Self::WHITELIST_ON, false);
                }
            }
            let now = now_millis();
            let last_read = self.last_read_at_ms.load(Ordering::SeqCst);
            let silent_ms = now - last_read;
            let reads = self.reads.load(Ordering::SeqCst);
            if silent_ms >= Self::SILENCE_MS && !silent {
                silent = true;
                (self.log)(&format!(
                    "QD: no bytes from the car for {}s (reads={reads})",
                    silent_ms / 1000
                ));
            } else if silent_ms < Self::SILENCE_MS && silent {
                silent = false;
                (self.log)("QD: the car is sending again");
            }
            if !is_bin && !streaming && args_at > 0 && now - args_at >= Self::PLAY_WAIT_MS {
                (self.log)(&format!(
                    "QD: no VIDEO_CTRL {}s after VIDEO_ARGS, starting video anyway",
                    Self::PLAY_WAIT_MS / 1000
                ));
                self.open_stream();
            }
            if tick.is_multiple_of(10) {
                let backlog = self
                    .queue
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .backlog_bytes;
                (self.log)(&format!(
                    "QD stats: reads={reads} videoFrames={frames_sent} videoBytes={video_bytes} backlog={backlog}"
                ));
            }
            let write_since = self.write_since_ms.load(Ordering::SeqCst);
            if let Some(reason) = Self::watchdog(
                now,
                self.started_at_ms,
                last_read,
                reads > 0,
                car_info,
                write_since,
            ) {
                self.stop(&reason);
                return;
            }
        }
    }

    pub fn handle_5a5a_frame(self: &Arc<Self>, msg_type: u8, payload_format: u8, payload: &[u8]) {
        {
            self.state.lock().unwrap_or_else(|e| e.into_inner()).json = true;
        }
        if payload_format == QdFrames::FORMAT_JSON {
            let text = String::from_utf8_lossy(payload);
            let parsed = serde_json::from_str::<Value>(&text).ok();
            let is_hb = msg_type == QdFrames::TYPE_CMD
                && parsed
                    .as_ref()
                    .and_then(|v| v.get("CMD"))
                    .and_then(|v| v.as_str())
                    == Some("HEARTBEAT");
            let should_log = if is_hb {
                let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                s.json_heartbeats_rx += 1;
                s.json_heartbeats_rx <= 2
            } else {
                true
            };
            if should_log {
                (self.log)(&format!("QD RX type={msg_type}: {text}"));
            }
            if let Some(val) = parsed {
                if msg_type == QdFrames::TYPE_CMD {
                    self.on_command(&val);
                } else if msg_type == QdFrames::TYPE_APP {
                    self.on_app_message(&val);
                }
            }
        } else if msg_type == QdFrames::TYPE_TOUCH {
            self.on_touch(payload);
        } else {
            let len = payload.len().min(64);
            (self.log_bytes)(
                &format!(
                    "QD RX type={msg_type} format={payload_format} size={}",
                    payload.len()
                ),
                &payload[..len],
            );
        }
    }

    fn on_command(self: &Arc<Self>, msg: &Value) {
        let cmd = msg.get("CMD").and_then(|v| v.as_str()).unwrap_or("");
        let para = msg.get("PARA");
        match cmd {
            "HEARTBEAT" => {
                let car_info = self
                    .state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .car_info;
                if !car_info {
                    self.resend_app_status();
                }
            }
            "CAR_INFO" => {
                let w = para
                    .and_then(|p| p.get("CarWidth"))
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0) as i32;
                let h = para
                    .and_then(|p| p.get("CarHeight"))
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0) as i32;
                let mirror_type = para
                    .and_then(|p| p.get("MirrorTypeReq"))
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0) as i32;
                let legal = para
                    .and_then(|p| p.get("CarFeature"))
                    .and_then(|f| f.get("legal_app_watch"))
                    .and_then(|v| v.as_i64())
                    == Some(1);
                {
                    let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                    s.car_info = true;
                    if w > 0 || h > 0 {
                        s.car_w = even(w.max(h));
                        s.car_h = even(w.min(h));
                    }
                    s.whitelist_wanted = legal;
                }
                let car_brand = para
                    .and_then(|p| p.get("CarBrand"))
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string);
                let car_model = ["CarModel", "CarName", "CarType", "DeviceName"]
                    .iter()
                    .find_map(|k| {
                        para.and_then(|p| p.get(*k))
                            .and_then(|v| v.as_str())
                            .map(str::trim)
                            .filter(|s| !s.is_empty())
                            .map(str::to_string)
                    });
                let car_id = ["CarUUID", "DeviceUUID"].iter().find_map(|k| {
                    para.and_then(|p| p.get(*k))
                        .and_then(|v| v.as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(str::to_string)
                });
                if car_brand.is_some() || car_model.is_some() || car_id.is_some() {
                    self.host.on_car_info(car_brand, car_model, car_id);
                }
                self.send_cmd("PHONE_INFO", Some(self.phone_info(w, h, mirror_type)));
                self.send_cmd("UPDATE_NOTIFY", Some(json!({"UpdateStatus": 5})));
            }
            "VIDEO_SUP_REQ" => {
                self.send_cmd(
                    "VIDEO_SUP_RSP",
                    Some(json!({"VideoFormat": 3, "VideoSupport": 1})),
                );
                let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                s.whitelist = s.whitelist_wanted;
            }
            "VIDEO_ARGS" => {
                {
                    let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                    let enc = para
                        .and_then(|p| p.get("EncodingType"))
                        .and_then(|v| v.as_i64())
                        .unwrap_or(0) as i32;
                    s.encoding_type = if enc > 0 { enc } else { 3 };
                    s.fps = para
                        .and_then(|p| p.get("FrameRate"))
                        .and_then(|v| v.as_i64())
                        .unwrap_or(0) as i32;
                    s.bit_rate = para
                        .and_then(|p| p.get("BitRate"))
                        .and_then(|v| v.as_i64())
                        .unwrap_or(0) as i32;
                    s.interval = para
                        .and_then(|p| p.get("FrameInterval"))
                        .and_then(|v| v.as_i64())
                        .unwrap_or(0) as i32;
                    s.video_args_at_ms = now_millis();
                }
                self.send_cmd(
                    "SPEECH_ARGS",
                    Some(json!({
                        "EncodingType": 1,
                        "SampleRate": 16000,
                        "ChannelConfig": 1,
                        "AudioFormat": 16
                    })),
                );
                self.configure();
            }
            "VIDEO_CTRL" => {
                if para
                    .and_then(|p| p.get("PlayStatus"))
                    .and_then(|v| v.as_i64())
                    == Some(1)
                {
                    let configured = self
                        .state
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .configured;
                    if !configured {
                        self.configure();
                    }
                    self.open_stream();
                }
            }
            "KEY_FRAME_REQ" => {
                self.state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .sps_needed = true;
                self.host.on_start_video();
            }
            "BT_ADDR" => {
                self.send_cmd("BT_RESULT", Some(json!({"Result": 2})));
            }
            "PHONE_KEYS" => {
                let code = para
                    .and_then(|p| p.get("PhoneKeys"))
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0);
                match code {
                    1 => self.host.on_key(1042), // Home
                    2 => self.host.on_key(1044), // Back
                    _ => {}
                }
            }
            "LAND_MODE_REQ" => {
                let orient = para
                    .and_then(|p| p.get("Orientation"))
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0);
                self.send_cmd(
                    "LAND_MODE_RSP",
                    Some(json!({"Orientation": orient, "Authority": 1, "StatusArg": 0})),
                );
            }
            _ => {}
        }
    }

    fn on_app_message(&self, msg: &Value) {
        let app_id = msg.get("AppID").and_then(|v| v.as_str()).unwrap_or("");
        let func_id = msg.get("FunctionID").and_then(|v| v.as_str()).unwrap_or("");
        if app_id == "Music" {
            match func_id {
                "Next" => self.host.on_key(KEYCODE_MEDIA_NEXT),
                "Prev" => self.host.on_key(KEYCODE_MEDIA_PREVIOUS),
                "PlayControl" | "PlayControlPlay" | "PlayControlPause" => {
                    self.host.on_key(KEYCODE_MEDIA_PLAY_PAUSE);
                }
                _ => {}
            }
        }
    }

    fn open_stream(self: &Arc<Self>) {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .streaming = true;
        let stream: Arc<dyn MirrorStream> = Arc::new(QdVideoStream {
            transport: Arc::downgrade(self),
        });
        self.host.on_data_stream_open(stream);
    }

    pub fn handle_bin_block(self: &Arc<Self>, b: &[u8], extra: &[u8]) {
        if b.len() < 76 {
            return;
        }
        {
            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if !s.bin {
                if s.json {
                    let len = b.len().min(96);
                    (self.log_bytes)("QD RX !BIN in a 5A5A session", &b[..len]);
                    return;
                }
                s.bin = true;
                s.car_info = true;
                (self.log)("QD: the car speaks the old !BIN format");
            }
        }
        let block_type = get_be_i32(b, 4);
        let action = get_be_i32(b, 28);
        let cmd = get_be_i32(b, 68);
        let value = get_be_i32(b, 72);

        if block_type == QdBin::TYPE_CMD && action == 1 && cmd == QdBin::CMD_HEARTBEAT {
            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if s.bin_heartbeats < 2 {
                (self.log)(&format!("QD RX !BIN heartbeat value={value}"));
            }
            s.bin_heartbeats += 1;
            drop(s);
            if value == 1 {
                let mut r = QdBin::reply(b, 76);
                put_be_i32(&mut r, 192, 1);
                self.enqueue(r, false);
            }
        } else if block_type == QdBin::TYPE_CMD && action == 1 {
            (self.log)(&format!("QD RX !BIN cmd={cmd} value={value}"));
            self.on_bin_command(b, cmd, value);
        } else if block_type == QdBin::TYPE_SCREEN && action == QdBin::ACTION_ENCODER_ARGS {
            {
                let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                s.fps = get_be_i32(b, 64);
                s.bit_rate = get_be_i32(b, 68);
                s.interval = get_be_i32(b, 72);
            }
            self.configure();
        } else if block_type == QdBin::TYPE_SCREEN {
            self.on_screen_request(b);
        } else if block_type == QdBin::TYPE_HU && action == 1 {
            let n = (get_be_i32(b, 64).max(0) as usize).min(extra.len());
            self.on_hu_msg(&extra[..n]);
        } else if block_type == QdBin::TYPE_HU && b[64..].iter().all(|&x| x == 0) {
            // Plain ack of our HuMsg.
        } else if block_type == QdBin::TYPE_TOUCH {
            self.on_bin_touch(b);
        } else {
            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if s.bin_other < 60 {
                let len = b.len().min(208);
                (self.log_bytes)(
                    &format!("QD RX !BIN type={block_type} action={action} cmd={cmd}"),
                    &b[..len],
                );
            }
            s.bin_other += 1;
        }
    }

    fn on_bin_command(self: &Arc<Self>, b: &[u8], cmd: i32, value: i32) {
        match cmd {
            QdBin::CMD_VERSION => {
                *LAST_CAPTURE.lock().unwrap_or_else(|e| e.into_inner()) = None;
                let w = get_be_i32(b, 128);
                let h = get_be_i32(b, 132);
                if w > 0 && h > 0 {
                    let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                    s.car_w = even(w.max(h));
                    s.car_h = even(w.min(h));
                }
                let (long_s, short_s, mw, mh) = self.phone_sizes();
                let mut r = QdBin::reply(b, 72);
                put_be_i32(&mut r, 192, self.display.sdk_int);
                put_be_i32(&mut r, 196, long_s);
                put_be_i32(&mut r, 200, short_s);
                put_be_i32(&mut r, 204, mw);
                put_be_i32(&mut r, 208, mh);
                self.enqueue(r, false);
                self.enqueue(QdBin::upgrade(), false);
                (self.log)("QD TX: Version reply + Upgrade");
            }
            QdBin::CMD_CAPTURE_SUPPORT => {
                let me = Arc::clone(self);
                let req_copy = b.to_vec();
                let _ = std::thread::Builder::new()
                    .name("QDLink-consent".to_string())
                    .spawn(move || {
                        std::thread::sleep(Duration::from_millis(Self::CONSENT_MS));
                        if me.closed.load(Ordering::SeqCst) {
                            return;
                        }
                        let mut r = QdBin::reply(&req_copy, 72);
                        put_be_i32(&mut r, 192, 1);
                        me.enqueue(r, false);
                        (me.log)("QD TX: MirrorSupport ret=1");
                    });
                std::thread::sleep(Duration::from_millis(300));
                self.send_hu("phoneready", &[], true);
                std::thread::sleep(Duration::from_millis(300));
                self.send_hu("phonereadynew", &[], true);
            }
            QdBin::CMD_PLAY_STATUS if value == 1 => {
                let configured = self
                    .state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .configured;
                if !configured {
                    let need_last = self
                        .state
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .bin_screen
                        .is_none();
                    if need_last {
                        if let Some(c) = LAST_CAPTURE
                            .lock()
                            .unwrap_or_else(|e| e.into_inner())
                            .clone()
                        {
                            (self.log)(
                                "QD: the car skipped its capture request, using its last one",
                            );
                            self.use_screen(&c.screen);
                            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                            s.fps = c.fps;
                            s.bit_rate = c.bit_rate;
                            s.interval = c.interval;
                        }
                    }
                    self.configure();
                }
                self.open_stream();
            }
            QdBin::CMD_KEY_FRAME => {
                self.host.on_start_video();
            }
            QdBin::CMD_LAND_MODE => {
                let mut r = QdBin::reply(b, 76);
                put_be_i32(&mut r, 192, value);
                put_be_i32(&mut r, 196, 1);
                self.enqueue(r, false);
                (self.log)(&format!("QD TX: LandMode {value} ok"));
            }
            _ => {}
        }
    }

    fn on_screen_request(&self, b: &[u8]) {
        (self.log_bytes)("QD RX !BIN screen request", &b[..b.len().min(208)]);
        self.use_screen(b);
        self.enqueue(QdBin::speech(), false);
    }

    fn use_screen(&self, b: &[u8]) {
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        s.bin_screen = Some(b.to_vec());
        if b.len() >= 192 {
            let w = get_be_i32(b, 64);
            let h = get_be_i32(b, 68);
            if w > 0 && h > 0 {
                s.car_w = even(w.max(h));
                s.car_h = even(w.min(h));
            }
            let enc = get_be_i32(b, 80);
            s.encoding_type = if enc > 0 { enc } else { 3 };
            s.fps = get_be_i32(b, 180);
            s.bit_rate = get_be_i32(b, 184);
            s.interval = get_be_i32(b, 188);
        }
    }

    fn on_hu_msg(&self, p: &[u8]) {
        let logic = QdBin::logic_id(p);
        let text = String::from_utf8_lossy(p);
        if logic.as_deref() != Some("heartbeat") {
            (self.log)(&format!("QD RX A6A6: {text}"));
        }
        match logic.as_deref() {
            Some("HUINFO") => {
                std::thread::sleep(Duration::from_millis(500));
                self.send_hu("phoneinitok", &[], true);
                self.send_hu("NEEDUPGRADE", &[QdBin::INT_1], true);
                self.state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .whitelist = has_legal_app_watch(&text);
            }
            Some("BTADDRESS") => {
                self.send_hu(
                    "BTADDRESS",
                    &[r#"{"D":0,"T":"s","V":"00:00:00:00:00:00"}"#],
                    true,
                );
            }
            Some("CARBTADDRESS") => {
                self.send_hu("COMPARE_OK", &[], true);
            }
            _ => {}
        }
    }

    fn on_bin_touch(&self, b: &[u8]) {
        if b.len() < 72 {
            return;
        }
        let event = u16::from_be_bytes([b[66], b[67]]);
        let x = i16::from_be_bytes([b[68], b[69]]) as i32;
        let y = i16::from_be_bytes([b[70], b[71]]) as i32;
        let count = i16::from_be_bytes([b[64], b[65]]);
        {
            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if s.touches < Self::TOUCHES_LOGGED {
                (self.log)(&format!(
                    "QD touch event=0x{event:x} count={count} x={x} y={y}"
                ));
            }
            s.touches += 1;
        }
        let ev = match event {
            0x8000 => ACTION_DOWN,
            0x8001 => ACTION_MOVE,
            _ => ACTION_UP,
        };
        self.host.on_touch(ev, x, y);
    }

    fn send_hu(&self, logic: &str, args: &[&str], log_line: bool) {
        if log_line {
            (self.log)(&format!("QD TX A6A6: {logic} {}", args.join(", ")));
        }
        self.enqueue(QdBin::hu_msg(&QdBin::a6a6(logic, args)), false);
    }

    fn resend_app_status(&self) {
        let now = now_millis();
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if s.app_status_resends >= Self::APP_STATUS_RESENDS
            || now - s.app_status_at_ms < Self::APP_STATUS_GAP_MS
        {
            return;
        }
        s.app_status_resends += 1;
        s.app_status_at_ms = now;
        let n = s.app_status_resends;
        drop(s);
        (self.log)(&format!(
            "QD TX: AppStatus again ({n}/{}), the car sends heartbeats but no CAR_INFO",
            Self::APP_STATUS_RESENDS
        ));
        self.enqueue(QdFrames::app_status(self.display.sdk_int), false);
    }

    fn configure(&self) {
        let (cfg, log_line) = {
            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            s.configured = true;
            if let Some(ref scr) = s.bin_screen {
                *LAST_CAPTURE.lock().unwrap_or_else(|e| e.into_inner()) = Some(QdLastCapture {
                    screen: scr.clone(),
                    fps: s.fps,
                    bit_rate: s.bit_rate,
                    interval: s.interval,
                });
            }
            let fps_v = if s.fps > 0 { s.fps } else { 30 };
            let br_v = if s.bit_rate > 0 {
                s.bit_rate
            } else {
                8_000_000
            };
            let msg = format!(
                "QD video: {}x{} fps={} bitRate={} (car asked fps={} bitRate={} interval={} type={})",
                s.car_w, s.car_h, fps_v, br_v, s.fps, s.bit_rate, s.interval, s.encoding_type
            );
            let c = CaptureConfig {
                width: s.car_w,
                height: s.car_h,
                want_fps: fps_v,
                want_encoder: 1,
                bit_rate: br_v,
                orientation: 0,
                display_id: 0,
                support_extend_protocol: 0,
                align: 2,
            };
            (c, msg)
        };
        (self.log)(&log_line);
        self.host.on_capture_config(cfg);
    }

    fn phone_sizes(&self) -> (i32, i32, i32, i32) {
        let s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let long_s = self.display.width_px.max(self.display.height_px).max(1);
        let short_s = self.display.width_px.min(self.display.height_px).max(1);
        let phone_aspect = long_s as f32 / short_s as f32;
        let (mw, mh) = if (s.car_w as f32 / s.car_h.max(1) as f32) > phone_aspect {
            (even((s.car_h as f32 * phone_aspect) as i32), s.car_h)
        } else {
            (s.car_w, even((s.car_w as f32 / phone_aspect) as i32))
        };
        (long_s, short_s, mw, mh)
    }

    fn phone_info(&self, w: i32, h: i32, mirror_type: i32) -> Value {
        let (long_s, short_s, mw, mh) = self.phone_sizes();
        json!({
            "PhoneWidth": long_s,
            "PhoneHeight": short_s,
            "MirrorWidth": mw,
            "MirrorHeight": mh,
            "PhoneWidthInApp": w,
            "PhoneHeightInApp": h,
            "MirrorWidthInApp": w,
            "MirrorHeightInApp": h,
            "MirrorTypeSupport": mirror_type,
            "Platform": 0,
            "PlatformVersion": self.display.sdk_int.to_string(),
            "Version": Self::QDLINK_VERSION,
            "PhoneBrand": self.display.manufacturer,
            "PhoneModel": self.display.model,
            "PhoneUUID": "",
            "PhoneName": "",
            "PhoneFeature": { "PassistMobileNum": "" },
            "PhoneSystemTime": 0
        })
    }

    fn on_touch(&self, p: &[u8]) {
        if p.len() < 15 {
            (self.log_bytes)("QD RX short touch", p);
            return;
        }
        let action = get_be_i32(p, 0);
        let declared_count = (p[4] as usize).clamp(1, 10);
        let fit_count = ((p.len() - 5) / 10).max(1);
        let count = declared_count.min(fit_count);
        let mut points = Vec::with_capacity(count);
        for idx in 0..count {
            let off = 5 + idx * 10;
            let id = p[off] as i32;
            let finger_action = p[off + 1] as i8 as i32;
            let x = f32::from_be_bytes(p[off + 2..off + 6].try_into().unwrap());
            let y = f32::from_be_bytes(p[off + 6..off + 10].try_into().unwrap());
            let ev = match finger_action {
                1 => ACTION_DOWN,
                2 => ACTION_UP,
                3 => ACTION_MOVE,
                _ if (0..=2).contains(&action) => action,
                _ => continue,
            };
            points.push(TouchPoint {
                id,
                action: ev,
                x,
                y,
            });
        }
        if points.is_empty() {
            return;
        }
        {
            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if s.touches < Self::TOUCHES_LOGGED {
                let first = &points[0];
                (self.log)(&format!(
                    "QD touch action={action} fingers={count} id={} ev={} x={} y={}",
                    first.id, first.action, first.x, first.y
                ));
            }
            s.touches += 1;
        }
        if points.len() > 1 {
            self.host.on_multi_touch(&points);
        } else {
            let first = &points[0];
            self.host
                .on_touch(first.action, first.x as i32, first.y as i32);
        }
    }

    pub fn split_annex_b_config_and_frame(au: &[u8]) -> (Option<Vec<u8>>, Option<Vec<u8>>) {
        let mut starts: Vec<(usize, usize)> = Vec::new();
        let mut i = 0usize;
        while i + 3 <= au.len() {
            if i + 4 <= au.len() && au[i..i + 4] == [0, 0, 0, 1] {
                starts.push((i, 4));
                i += 4;
            } else if au[i..i + 3] == [0, 0, 1] {
                starts.push((i, 3));
                i += 3;
            } else {
                i += 1;
            }
        }
        if starts.is_empty() {
            let nt = QdFrames::nal_type(au);
            return if nt == 7 || nt == 8 {
                (Some(au.to_vec()), None)
            } else {
                (None, Some(au.to_vec()))
            };
        }
        let mut cfg = Vec::new();
        let mut frm = Vec::new();
        for (idx, &(sc_pos, sc_len)) in starts.iter().enumerate() {
            let end = starts.get(idx + 1).map_or(au.len(), |n| n.0);
            let hdr_idx = sc_pos + sc_len;
            if hdr_idx >= end {
                continue;
            }
            let nal_type = (au[hdr_idx] & 0x1F) as i32;
            if nal_type == 7 || nal_type == 8 {
                cfg.extend_from_slice(&au[sc_pos..end]);
            } else {
                frm.extend_from_slice(&au[sc_pos..end]);
            }
        }
        (
            (!cfg.is_empty()).then_some(cfg),
            (!frm.is_empty()).then_some(frm),
        )
    }

    fn write_video_aus(&self, data: &[u8]) {
        let mut off = 0usize;
        while off + 4 <= data.len() {
            let n = i32::from_le_bytes(data[off..off + 4].try_into().unwrap());
            off += 4;
            if n <= 0 || off + (n as usize) > data.len() {
                return;
            }
            let n_u = n as usize;
            let raw_au = &data[off..off + n_u];
            off += n_u;
            let (cfg_opt, frame_opt) = Self::split_annex_b_config_and_frame(raw_au);
            if let Some(cfg) = cfg_opt {
                let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                s.parameter_sets = Some(cfg);
                s.sps_needed = true;
            }
            let Some(ref frame_au) = frame_opt else {
                continue;
            };
            let au = frame_au.as_slice();
            let nal = QdFrames::nal_type(au);
            let is_idr = nal == 5;
            let frame_meta = {
                let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
                if s.waiting_for_key && !is_idr {
                    None
                } else {
                    if is_idr && s.waiting_for_key {
                        s.waiting_for_key = false;
                        s.sps_needed = true;
                    }
                    let ext = QdFrames::video_ext(
                        s.car_w,
                        s.car_h,
                        s.encoding_type,
                        s.fps,
                        s.bit_rate,
                        s.interval,
                    );
                    let bh = s
                        .bin_screen
                        .clone()
                        .unwrap_or_else(|| QdBin::block(QdBin::TYPE_SCREEN, 0, 28, 88));
                    let want_sps = s.sps_needed || is_idr || s.frames_sent == 0;
                    if !s.bin && want_sps {
                        s.sps_needed = false;
                    }
                    Some((
                        s.bin,
                        s.parameter_sets.clone(),
                        ext,
                        bh,
                        s.frames_sent,
                        want_sps,
                    ))
                }
            };
            let Some((is_bin, param_sets, ext, bin_hdr, sent_before, send_sps)) = frame_meta else {
                continue;
            };

            if is_bin {
                if nal != 1 {
                    if let Some(ref ps) = param_sets {
                        self.enqueue_video(
                            self.build_bin_frame(ps, &bin_hdr, sent_before == 0),
                            true,
                            true,
                        );
                    }
                }
                self.enqueue_video(
                    self.build_bin_frame(au, &bin_hdr, sent_before == 0),
                    true,
                    is_idr,
                );
            } else {
                if send_sps {
                    if let Some(ref ps) = param_sets {
                        self.enqueue_video(
                            QdFrames::frame_with_padding(
                                QdFrames::TYPE_VIDEO,
                                QdFrames::FORMAT_H264,
                                ps,
                                &ext,
                                self.pad_512,
                            ),
                            true,
                            true,
                        );
                    }
                }
                self.enqueue_video(
                    QdFrames::frame_with_padding(
                        QdFrames::TYPE_VIDEO,
                        QdFrames::FORMAT_H264,
                        au,
                        &ext,
                        self.pad_512,
                    ),
                    true,
                    is_idr,
                );
            }

            let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            s.frames_sent += 1;
            s.video_bytes += n_u as u64;
            if s.frames_sent <= 3 {
                (self.log)(&format!(
                    "QD video frame #{} ({n_u} bytes, nal {nal})",
                    s.frames_sent
                ));
            }
        }
    }

    fn build_bin_frame(&self, au: &[u8], base_screen: &[u8], log_hdr: bool) -> Vec<u8> {
        let total = QdBin::SIZE + au.len().div_ceil(QdBin::SIZE) * QdBin::SIZE;
        let (long_s, short_s, _, _) = self.phone_sizes();
        let (car_w, car_h) = {
            let s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            (s.car_w, s.car_h)
        };
        let mut hdr = QdBin::reply(base_screen, 208);
        let rate_raw = get_be_i32(&hdr, 180);
        let rate = if rate_raw > 0 { rate_raw } else { 24 };
        let gop_raw = get_be_i32(&hdr, 188);
        let gop = if gop_raw > 0 { gop_raw } else { 4 };
        let br = get_be_i32(&hdr, 184);
        put_be_i32(&mut hdr, 8, total as i32);
        put_be_i32(&mut hdr, 92, au.len() as i32);
        put_be_i32(&mut hdr, 100, long_s);
        put_be_i32(&mut hdr, 104, short_s);
        put_be_i32(&mut hdr, 116, car_w);
        put_be_i32(&mut hdr, 120, car_h);
        put_be_i32(&mut hdr, 132, 3);
        put_be_i32(&mut hdr, 136, 90);
        put_be_i32(&mut hdr, 140, 1);
        put_be_i32(&mut hdr, 148, 1920);
        put_be_i32(&mut hdr, 152, 1080);
        put_be_i32(&mut hdr, 180, rate);
        put_be_i32(&mut hdr, 188, gop);
        put_be_i32(&mut hdr, 192, rate);
        put_be_i32(&mut hdr, 196, br);
        put_be_i32(&mut hdr, 200, gop);
        put_be_i32(&mut hdr, 204, 1);
        if log_hdr {
            (self.log_bytes)("QD TX !BIN video header", &hdr[..208]);
        }
        let mut out = vec![0u8; total];
        out[..QdBin::SIZE].copy_from_slice(&hdr);
        out[QdBin::SIZE..QdBin::SIZE + au.len()].copy_from_slice(au);
        out
    }

    pub fn watchdog(
        now: i64,
        started_at: i64,
        last_read_at: i64,
        car_spoke: bool,
        car_info: bool,
        write_since: i64,
    ) -> Option<String> {
        let silent = now - last_read_at;
        let stuck = if write_since == 0 {
            0
        } else {
            now - write_since
        };
        if car_spoke && silent >= Self::SILENT_CLOSE_MS {
            Some(format!(
                "watchdog: no bytes from the car for {}s",
                silent / 1000
            ))
        } else if stuck >= Self::STUCK_CLOSE_MS
            && (silent >= Self::CAR_TALKING_MS || stuck >= Self::STUCK_TALKING_CLOSE_MS)
        {
            Some(format!(
                "watchdog: a write has been stuck for {}s",
                stuck / 1000
            ))
        } else if !car_info && now - started_at >= Self::HANDSHAKE_MS {
            Some(format!(
                "watchdog: no CAR_INFO after {}s",
                Self::HANDSHAKE_MS / 1000
            ))
        } else {
            None
        }
    }
}

impl CarTransport for QdTransport {
    fn stop(&self, reason: &str) {
        // Send a clean PlayStatus=0 soft-close BEFORE flipping `closed=true` so
        // `write_loop` actually transmits it to the car while the USB link is healthy.
        let write_since = self.write_since_ms.load(Ordering::SeqCst);
        let write_stuck = write_since != 0 && now_millis().saturating_sub(write_since) >= 1_000;
        let send_soft_close = {
            let s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            !self.closed.load(Ordering::SeqCst)
                && !s.bin
                && reason == "stopped by user"
                && !write_stuck
        };
        if send_soft_close {
            let soft_close = QdFrames::json_with_padding(
                QdFrames::TYPE_CMD,
                r#"{"CMD":"VIDEO_CTRL","PARA":{"PlayStatus":0}}"#,
                self.pad_512,
            );
            {
                let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
                // Drop queued video frames so the soft-close goes out immediately.
                q.items.retain(|i| !i.video);
                q.backlog_bytes = q.items.iter().map(|i| i.bytes.len()).sum();
                q.backlog_bytes += soft_close.len();
                q.items.push_back(QdQueued {
                    bytes: soft_close,
                    video: false,
                    at: Instant::now(),
                });
                self.queue_cv.notify_all();
            }
            let deadline = Instant::now() + Duration::from_millis(100);
            while Instant::now() < deadline {
                let empty = self
                    .queue
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .items
                    .is_empty();
                if empty && self.write_since_ms.load(Ordering::SeqCst) == 0 {
                    break;
                }
                std::thread::sleep(Duration::from_millis(5));
            }
        }
        if self.closed.swap(true, Ordering::SeqCst) {
            return;
        }
        let (reads, frames) = {
            let s = self.state.lock().unwrap_or_else(|e| e.into_inner());
            (self.reads.load(Ordering::SeqCst), s.frames_sent)
        };
        (self.log)(&format!(
            "QD session closed: {reason} (reads={reads} videoFrames={frames})"
        ));
        // Lock `self.queue` after setting `closed = true` before notifying `queue_cv`
        // so `write_loop` can never suffer a lost wakeup and sleep forever.
        {
            let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
            q.items.clear();
            q.backlog_bytes = 0;
            self.queue_cv.notify_all();
        }
        if let Some(close_io) = self
            .on_close_io
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            close_io();
        }
        *self.writer.lock().unwrap_or_else(|e| e.into_inner()) = None;
        *self.reader.lock().unwrap_or_else(|e| e.into_inner()) = None;
        (self.on_closed)(reason);
    }
}

fn has_legal_app_watch(text: &str) -> bool {
    let bytes = text.as_bytes();
    let needle = b"legal_app_watch";
    let mut i = 0;
    while i + needle.len() < bytes.len() {
        if &bytes[i..i + needle.len()] == needle {
            let mut j = i + needle.len();
            let mut had_non_word = false;
            while j < bytes.len() {
                let c = bytes[j] as char;
                if c.is_ascii_alphanumeric() || c == '_' {
                    break;
                }
                had_non_word = true;
                j += 1;
            }
            if had_non_word && j < bytes.len() && bytes[j] == b'1' {
                return true;
            }
        }
        i += 1;
    }
    false
}

fn even(v: i32) -> i32 {
    if v % 2 != 0 {
        v + 1
    } else {
        v
    }
}

fn put_be_i32(dst: &mut [u8], off: usize, v: i32) {
    dst[off..off + 4].copy_from_slice(&v.to_be_bytes());
}

fn get_be_i32(src: &[u8], off: usize) -> i32 {
    i32::from_be_bytes([src[off], src[off + 1], src[off + 2], src[off + 3]])
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mirror::test_helpers::FakeMirrorHost;

    fn hex(s: &str) -> Vec<u8> {
        s.split_whitespace()
            .map(|x| u8::from_str_radix(x, 16).unwrap())
            .collect()
    }

    #[test]
    fn frames_match_the_protocol_notes() {
        let hb = QdFrames::json(QdFrames::TYPE_CMD, r#"{"CMD":"HEARTBEAT"}"#);
        assert_eq!(512, hb.len());
        assert_eq!(
            hex("35 41 35 41 00 00 00 23 00 00 00 00 00 01 00 00"),
            hb[..16]
        );

        let ext = QdFrames::video_ext(1280, 720, 3, 30, 4_000_000, 2);
        let video = QdFrames::frame(
            QdFrames::TYPE_VIDEO,
            QdFrames::FORMAT_H264,
            &[0u8; 1000],
            &ext,
        );
        assert_eq!(1536, video.len());
        let expected = hex("35 41 35 41 00 00 04 18 00 20 01 00 00 02 00 00 \
             00 20 01 00 00 00 05 00 00 00 02 d0 00 5a 01 03 \
             00 00 00 1e 00 3d 09 00 00 00 00 02 01 00 00 00");
        assert_eq!(expected, video[..48]);
    }

    #[test]
    fn reader_handles_padded_split_and_unpadded_frames() {
        let mut got = Vec::new();
        let mut junk = Vec::new();
        let mut reader = QdReader::new();
        let padded = QdFrames::frame(
            QdFrames::TYPE_VIDEO,
            QdFrames::FORMAT_H264,
            &[0u8; 700],
            &[],
        );
        reader.feed(
            &padded[..512],
            |t, _, p| got.push((t, p.len())),
            |_, _| {},
            |j| junk.push(j.len()),
        );
        reader.feed(
            &padded[512..1024],
            |t, _, p| got.push((t, p.len())),
            |_, _| {},
            |j| junk.push(j.len()),
        );
        let small = QdFrames::json(QdFrames::TYPE_CMD, r#"{"CMD":"CAR_INFO"}"#);
        let unpadded = &small[..16 + 18];
        let mut combined = hex("01 02");
        combined.extend_from_slice(unpadded);
        combined.extend_from_slice(unpadded);
        reader.feed(
            &combined,
            |t, _, p| got.push((t, p.len())),
            |_, _| {},
            |j| junk.push(j.len()),
        );
        assert_eq!(vec![(1, 700), (0, 18), (0, 18)], got);
        assert_eq!(vec![2], junk);
    }

    #[test]
    fn old_format_matches_geely_capture() {
        assert_eq!(
            0xb83b,
            QdBin::crc16(b"A6A6010000003110QDRIVE_ASSISTANT09BTADDRESS00")
        );
        assert_eq!(
            b"A6A6000000003110QDRIVE_ASSISTANT09BTADDRESS00569f",
            &QdBin::a6a6("BTADDRESS", &[])[..]
        );
        assert_eq!(
            br#"A6A6000000005110QDRIVE_ASSISTANT0cLEGAL_APP_ON0100000015{"D":0,"T":"i","V":1}f441"#,
            &QdBin::a6a6("LEGAL_APP_ON", &[r#"{"D":0,"T":"i","V":1}"#])[..]
        );

        let text = QdBin::a6a6("HUINFO", &["x"]);
        let mut hu = QdBin::block(QdBin::TYPE_HU, 1, 0, 0);
        put_be_i32(&mut hu, 8, 1024);
        put_be_i32(&mut hu, 64, text.len() as i32);
        let mut text_padded = vec![0u8; 512];
        text_padded[..text.len()].copy_from_slice(&text);
        let mut version = QdBin::block(QdBin::TYPE_CMD, 1, 128, 128);
        put_be_i32(&mut version, 68, QdBin::CMD_VERSION);

        let mut got = Vec::new();
        let mut reader = QdReader::new();
        reader.feed(&hu, |_, _, _| {}, |_, _| {}, |j| panic!("junk {}", j.len()));
        let mut second = text_padded;
        second.extend_from_slice(&version);
        reader.feed(
            &second,
            |_, _, _| {},
            |b, extra| {
                if b[7] as i32 == QdBin::TYPE_HU {
                    got.push(QdBin::logic_id(&extra[..text.len()]).unwrap());
                } else {
                    got.push(format!("cmd {}", b[71]));
                }
            },
            |j| panic!("junk {}", j.len()),
        );
        assert_eq!(vec!["HUINFO".to_string(), "cmd 3".to_string()], got);
    }

    #[test]
    fn reopened_mid_session_keeps_screen_it_asked_for() {
        let drive = |blocks: &[Vec<u8>]| -> CaptureConfig {
            let host = Arc::new(FakeMirrorHost::default());
            let qd = QdTransport::new(
                None,
                None,
                PhoneDisplayInfo::default(),
                Arc::clone(&host) as Arc<dyn MirrorHost>,
                Arc::new(|_| {}),
                Arc::new(|_, _| {}),
                Box::new(|_| {}),
            );
            for b in blocks {
                qd.handle_bin_block(b, &[]);
            }
            let cfg = host
                .captured_configs
                .lock()
                .unwrap()
                .last()
                .unwrap()
                .clone();
            cfg
        };

        let mut screen = QdBin::block(QdBin::TYPE_SCREEN, 1, 128, 128);
        put_be_i32(&mut screen, 64, 1536);
        put_be_i32(&mut screen, 68, 576);
        let mut args = QdBin::block(QdBin::TYPE_SCREEN, QdBin::ACTION_ENCODER_ARGS, 128, 128);
        put_be_i32(&mut args, 68, 2_265_600);
        put_be_i32(&mut args, 72, 2);
        let mut play = QdBin::block(QdBin::TYPE_CMD, 1, 128, 128);
        put_be_i32(&mut play, 68, QdBin::CMD_PLAY_STATUS);
        put_be_i32(&mut play, 72, 1);

        let first = drive(&[screen, args, play.clone()]);
        assert_eq!((1536, 576), (first.width, first.height));
        assert_eq!(first, drive(&[play]));
    }

    #[test]
    fn car_that_started_on_5a5a_stays_on_it() {
        let host = Arc::new(FakeMirrorHost::default());
        let qd = QdTransport::new(
            None,
            None,
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(|_| {}),
        );
        qd.handle_5a5a_frame(99, 0, &[]);
        let mut screen = QdBin::block(QdBin::TYPE_SCREEN, 1, 128, 128);
        put_be_i32(&mut screen, 64, 1536);
        put_be_i32(&mut screen, 68, 576);
        let mut play = QdBin::block(QdBin::TYPE_CMD, 1, 128, 128);
        put_be_i32(&mut play, 68, QdBin::CMD_PLAY_STATUS);
        put_be_i32(&mut play, 72, 1);
        qd.handle_bin_block(&screen, &[]);
        qd.handle_bin_block(&play, &[]);
        assert!(host.captured_configs.lock().unwrap().is_empty());
    }

    #[test]
    fn watchdog_ends_only_sessions_car_stopped_serving() {
        let w = |now, last_read, spoke, info, write_since| {
            QdTransport::watchdog(now, 0, last_read, spoke, info, write_since)
        };
        assert!(w(60_000, 46_000, true, true, 0).is_none());
        assert!(w(60_000, 45_000, true, true, 0).is_some());
        assert!(w(60_000, 0, false, true, 0).is_none());
        assert!(w(60_000, 60_000, true, true, 49_000).is_none());
        assert!(w(60_000, 54_000, true, true, 49_000).is_some());
        assert!(w(60_000, 60_000, true, true, 39_000).is_some());
        assert!(w(11_000, 11_000, true, false, 0).is_none());
        assert!(w(12_000, 12_000, true, false, 0).is_some());
    }

    #[test]
    fn wifi_frames_are_unpadded_and_phone_keys_music_and_bt_work() {
        let unpadded =
            QdFrames::json_with_padding(QdFrames::TYPE_CMD, r#"{"CMD":"HEARTBEAT"}"#, false);
        assert_eq!(16 + 19, unpadded.len());

        let host = Arc::new(FakeMirrorHost::default());
        let qd = QdTransport::new_wifi(
            None,
            None,
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(|_| {}),
        );

        qd.handle_5a5a_frame(
            QdFrames::TYPE_CMD,
            QdFrames::FORMAT_JSON,
            br#"{"CMD":"BT_ADDR","PARA":{"BluetoothAddr":"AA:BB:CC:DD:EE:FF","BluetoothStatus":0}}"#,
        );
        qd.handle_5a5a_frame(
            QdFrames::TYPE_CMD,
            QdFrames::FORMAT_JSON,
            br#"{"CMD":"PHONE_KEYS","PARA":{"PhoneKeys":2}}"#,
        );
        qd.handle_5a5a_frame(
            QdFrames::TYPE_APP,
            QdFrames::FORMAT_JSON,
            br#"{"AppID":"Music","FunctionID":"Next","Para":{}}"#,
        );

        let keys = host.keys.lock().unwrap().clone();
        assert_eq!(vec![1044, KEYCODE_MEDIA_NEXT], keys);

        let queued = qd.queue.lock().unwrap();
        let bt_reply = queued
            .items
            .iter()
            .map(|i| String::from_utf8_lossy(&i.bytes[16..]).into_owned())
            .find(|s| s.contains("BT_RESULT"))
            .expect("expected BT_RESULT reply");
        assert!(bt_reply.contains(r#""Result":2"#));
    }

    #[test]
    fn split_annex_b_handles_bundled_sps_pps_idr() {
        let bundled = [
            0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, // SPS
            0, 0, 0, 1, 0x68, 0xCE, 0x3C, 0x80, // PPS
            0, 0, 0, 1, 0x65, 0x88, 0x84, 0x21, // IDR
        ];
        let (cfg, frm) = QdTransport::split_annex_b_config_and_frame(&bundled);
        let cfg = cfg.expect("expected SPS+PPS");
        let frm = frm.expect("expected IDR");
        assert_eq!(QdFrames::nal_type(&cfg), 7);
        assert_eq!(cfg.len(), 16);
        assert_eq!(QdFrames::nal_type(&frm), 5);
        assert_eq!(frm.len(), 8);
    }

    #[test]
    fn qd_5a5a_multi_touch_parses_two_fingers() {
        #[derive(Default)]
        struct MultiHost {
            multi: Mutex<Vec<Vec<TouchPoint>>>,
        }
        impl MirrorHost for MultiHost {
            fn on_capture_config(&self, _: CaptureConfig) {}
            fn on_start_video(&self) -> bool {
                true
            }
            fn on_touch(&self, _: i32, _: i32, _: i32) {}
            fn on_multi_touch(&self, points: &[TouchPoint]) {
                self.multi.lock().unwrap().push(points.to_vec());
            }
            fn on_key(&self, _: i32) {}
            fn on_data_stream_open(&self, _: Arc<dyn MirrorStream>) {}
            fn on_data_stream_closed(&self, _: i32) {}
            fn on_frame_requested(&self, _: Arc<dyn MirrorStream>) {}
        }

        let host = Arc::new(MultiHost::default());
        let qd = QdTransport::new_wifi(
            None,
            None,
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(|_| {}),
        );

        let mut payload = Vec::new();
        payload.extend_from_slice(&0i32.to_be_bytes()); // action
        payload.push(2); // 2 fingers
                         // finger 0
        payload.push(0); // id
        payload.push(1); // DOWN
        payload.extend_from_slice(&120.5f32.to_be_bytes());
        payload.extend_from_slice(&240.25f32.to_be_bytes());
        // finger 1
        payload.push(1); // id
        payload.push(1); // DOWN
        payload.extend_from_slice(&400.0f32.to_be_bytes());
        payload.extend_from_slice(&500.0f32.to_be_bytes());

        qd.handle_5a5a_frame(QdFrames::TYPE_TOUCH, 0, &payload);
        let captured = host.multi.lock().unwrap();
        assert_eq!(captured.len(), 1);
        assert_eq!(captured[0].len(), 2);
        assert_eq!(captured[0][0].id, 0);
        assert_eq!(captured[0][0].action, ACTION_DOWN);
        assert!((captured[0][0].x - 120.5).abs() < 0.01);
        assert_eq!(captured[0][1].id, 1);
        assert!((captured[0][1].y - 500.0).abs() < 0.01);
    }

    #[test]
    fn video_backpressure_caps_queue_and_preserves_control_frames() {
        let host = Arc::new(FakeMirrorHost::default());
        let qd = QdTransport::new_wifi(
            None,
            None,
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(|_| {}),
        );

        qd.enqueue(vec![1; 10], false); // control frame
        for i in 0..10u8 {
            qd.enqueue_video(vec![i; 20], true, false); // non-key P-frames
        }
        // Overflow flushes stale video frames cleanly, keeps control frame, and waits for IDR.
        {
            let q = qd.queue.lock().unwrap();
            assert_eq!(1, q.items.iter().filter(|i| !i.video).count());
            assert!(
                q.items.iter().filter(|i| i.video).count() <= QdTransport::MAX_QUEUED_VIDEO_FRAMES
            );
        }
        assert!(qd.state.lock().unwrap().sps_needed);
        assert!(qd.state.lock().unwrap().waiting_for_key);

        // Sending a fresh keyframe resets and queues cleanly without touching control frame.
        qd.enqueue_video(vec![99; 24], true, true);
        let q = qd.queue.lock().unwrap();
        assert_eq!(1, q.items.iter().filter(|i| !i.video).count());
        assert!(q.items.iter().any(|i| i.video && i.bytes[0] == 99));
    }

    #[test]
    fn control_frames_jump_ahead_of_queued_video_frames() {
        let host = Arc::new(FakeMirrorHost::default());
        let qd = QdTransport::new_wifi(
            None,
            None,
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(|_| {}),
        );

        qd.enqueue_video(vec![0xA1; 32], true, false);
        qd.enqueue_video(vec![0xA2; 32], true, false);
        qd.enqueue(vec![0xC1; 16], false);
        qd.enqueue(vec![0xC2; 16], false);

        let q = qd.queue.lock().unwrap();
        let tags: Vec<(bool, u8)> = q.items.iter().map(|i| (i.video, i.bytes[0])).collect();
        assert_eq!(
            vec![(false, 0xC1), (false, 0xC2), (true, 0xA1), (true, 0xA2)],
            tags
        );
    }

    #[test]
    fn stop_sends_video_ctrl_play_status_zero_before_close_io() {
        struct CaptureWriter {
            buf: Arc<Mutex<Vec<u8>>>,
        }
        impl Write for CaptureWriter {
            fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
                self.buf.lock().unwrap().extend_from_slice(data);
                Ok(data.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }

        let captured = Arc::new(Mutex::new(Vec::<u8>::new()));
        let host = Arc::new(FakeMirrorHost::default());
        let events = Arc::new(Mutex::new(Vec::<&'static str>::new()));
        let ev_closed = Arc::clone(&events);
        let qd = QdTransport::new_wifi(
            None,
            Some(Box::new(CaptureWriter {
                buf: Arc::clone(&captured),
            })),
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(move |_| ev_closed.lock().unwrap().push("on_closed")),
        );
        let ev_io = Arc::clone(&events);
        qd.set_close_io_hook(Box::new(move || ev_io.lock().unwrap().push("close_io")));
        qd.start();
        std::thread::sleep(Duration::from_millis(20));

        qd.stop("stopped by user");

        let wire = String::from_utf8_lossy(&captured.lock().unwrap()).to_string();
        assert!(
            wire.contains(r#""PlayStatus":0"#),
            "expected VIDEO_CTRL PlayStatus=0 on wire, got: {wire}"
        );
        assert_eq!(vec!["close_io", "on_closed"], *events.lock().unwrap());
    }

    #[test]
    fn stress_qd_burst_1000_frames_slow_writer_zero_deadlock_preserves_control() {
        struct SlowSink {
            bytes: Arc<Mutex<usize>>,
        }
        impl Write for SlowSink {
            fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
                std::thread::sleep(Duration::from_micros(150));
                *self.bytes.lock().unwrap() += data.len();
                Ok(data.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }

        let written = Arc::new(Mutex::new(0usize));
        let host = Arc::new(FakeMirrorHost::default());
        let qd = QdTransport::new_wifi(
            None,
            Some(Box::new(SlowSink {
                bytes: Arc::clone(&written),
            })),
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(|_| {}),
        );
        qd.start();

        // Feed SPS/PPS + 1000 mixed IDR and P-frames + control frames at burst speed.
        let sps_pps: Vec<u8> = vec![0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, 0, 0, 0, 1, 0x68, 0xCE];
        let idr: Vec<u8> = {
            let mut v = vec![0, 0, 0, 1, 0x65];
            v.extend(std::iter::repeat_n(0xAAu8, 512));
            v
        };
        let pframe: Vec<u8> = {
            let mut v = vec![0, 0, 0, 1, 0x41];
            v.extend(std::iter::repeat_n(0x55u8, 256));
            v
        };
        let wrap_au = |au: &[u8]| -> Vec<u8> {
            let mut out = (au.len() as i32).to_le_bytes().to_vec();
            out.extend_from_slice(au);
            out
        };

        qd.write_video_aus(&wrap_au(&sps_pps));
        for i in 0..1000usize {
            if i % 50 == 0 {
                qd.send_json(QdFrames::TYPE_CMD, r#"{"CMD":"HEARTBEAT"}"#, false);
            }
            if i % 60 == 0 {
                qd.write_video_aus(&wrap_au(&idr));
            } else {
                qd.write_video_aus(&wrap_au(&pframe));
            }
            // Queue must always stay tightly bounded.
            let vq = qd
                .queue
                .lock()
                .unwrap()
                .items
                .iter()
                .filter(|x| x.video)
                .count();
            assert!(
                vq <= QdTransport::MAX_QUEUED_VIDEO_FRAMES + 1,
                "video queue grew unbounded: {vq}"
            );
        }
        qd.stop("stopped by user");
        assert!(*written.lock().unwrap() > 0);
    }

    #[test]
    fn stop_invokes_close_io_hook_before_on_closed() {
        let events = Arc::new(Mutex::new(Vec::<&'static str>::new()));
        let ev_closed = Arc::clone(&events);
        let host = Arc::new(FakeMirrorHost::default());
        let qd = QdTransport::new_wifi(
            None,
            None,
            PhoneDisplayInfo::default(),
            Arc::clone(&host) as Arc<dyn MirrorHost>,
            Arc::new(|_| {}),
            Arc::new(|_, _| {}),
            Box::new(move |_| ev_closed.lock().unwrap().push("on_closed")),
        );
        let ev_io = Arc::clone(&events);
        qd.set_close_io_hook(Box::new(move || ev_io.lock().unwrap().push("close_io")));

        qd.stop("test close");
        qd.stop("duplicate");
        assert_eq!(vec!["close_io", "on_closed"], *events.lock().unwrap());
    }

    #[test]
    fn stress_qd_rapid_start_stop_25x_never_deadlocks_writer() {
        struct NullSink;
        impl Write for NullSink {
            fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
                Ok(data.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }

        let host = Arc::new(FakeMirrorHost::default());
        let mut sessions = Vec::with_capacity(25);
        for _ in 0..25 {
            let qd = QdTransport::new_wifi(
                None,
                Some(Box::new(NullSink)),
                PhoneDisplayInfo::default(),
                Arc::clone(&host) as Arc<dyn MirrorHost>,
                Arc::new(|_| {}),
                Arc::new(|_, _| {}),
                Box::new(|_| {}),
            );
            qd.start();
            qd.send_json(QdFrames::TYPE_CMD, r#"{"CMD":"HEARTBEAT"}"#, false);
            qd.stop("stopped by user");
            sessions.push(qd);
        }

        let deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < deadline {
            if sessions.iter().all(|s| Arc::strong_count(s) == 1) {
                break;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
        for (idx, s) in sessions.iter().enumerate() {
            assert_eq!(
                1,
                Arc::strong_count(s),
                "session #{idx} leaked writer/timer thread (strong_count={})",
                Arc::strong_count(s)
            );
        }
    }
}
