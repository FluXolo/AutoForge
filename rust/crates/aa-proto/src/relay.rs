//! Spare-phone wireless relay protocol & discovery for USB-only head units.
//!
//! When the car head unit has no Wi-Fi (e.g., Egypt 12.3" Geely Emgrand Luxury 2027),
//! an old spare Android phone stays plugged into the car's USB port (`Car Dongle` mode),
//! discovers the main phone over the mobile hotspot / Wi-Fi LAN (UDP `18528`),
//! authenticates with a 4-digit pairing PIN (`SHA-256` constant-time digest check over
//! TCP `18527`), and tunnels Android Auto's TLSv1.2 TCP session directly from the main
//! phone (`Pocket Relay` mode) straight into the car.

use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use sha2::{Digest, Sha256};

pub const RELAY_TCP_PORT: u16 = 18527;
pub const RELAY_UDP_PORT: u16 = 18528;
pub const REVERSE_RELAY_PORT: u16 = 18529;
pub const RELAY_MAGIC: &[u8; 8] = b"RAA_RLY1";
pub const RELAY_PROBE_MAGIC: &[u8; 8] = b"RAA_PRB1";
pub const REVERSE_MAGIC: &[u8; 8] = b"RAA_REV1";
pub const DISCOVER_REQ: &[u8] = b"RAA_DISCOVER_V1";
pub const HOST_PREFIX: &str = "RAA_HOST_V1";

const RESP_OK: &[u8; 4] = b"OK\0\0";
const RESP_BAD_PIN: &[u8; 4] = b"BADP";
const RESP_NO_AA: &[u8; 4] = b"NOAA";
const REV_CMD_PING: &[u8; 4] = b"PING";
const REV_CMD_PONG: &[u8; 4] = b"PONG";
const REV_CMD_OPEN: &[u8; 4] = b"OPEN";
const REV_RESP_RDY: &[u8; 4] = b"RDY\0";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RelayHostInfo {
    pub ip: String,
    pub port: u16,
    pub aa_ready: bool,
    pub name: String,
}

#[derive(Debug, thiserror::Error)]
pub enum RelayError {
    #[error("relay pairing PIN rejected")]
    BadPin,
    #[error("main phone Android Auto server is not running")]
    NoAaServer,
    #[error("relay protocol error: {0}")]
    Protocol(String),
    #[error("relay I/O error: {0}")]
    Io(#[from] io::Error),
}

pub fn pin_digest(pin: &str) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(b"rustAAbridge-relay-v1:");
    hasher.update(pin.trim().as_bytes());
    let out = hasher.finalize();
    let mut bytes = [0u8; 32];
    bytes.copy_from_slice(&out);
    bytes
}

pub fn pin_digest_hex(pin: &str) -> String {
    let bytes = pin_digest(pin);
    let mut s = String::with_capacity(64);
    for b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

fn ct_eq(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

pub fn format_host_reply(tcp_port: u16, aa_ready: bool, device_name: &str) -> Vec<u8> {
    let safe_name: String = device_name
        .chars()
        .map(|c| match c {
            '|' | '\r' | '\n' => ' ',
            _ => c,
        })
        .take(48)
        .collect();
    let ready_flag = if aa_ready { 1 } else { 0 };
    format!("{HOST_PREFIX}|{tcp_port}|{ready_flag}|{}", safe_name.trim()).into_bytes()
}

pub fn parse_host_reply(data: &[u8], sender_ip: IpAddr) -> Option<RelayHostInfo> {
    let text = std::str::from_utf8(data).ok()?.trim();
    let mut parts = text.splitn(4, '|');
    let magic = parts.next()?;
    if magic != HOST_PREFIX {
        return None;
    }
    let port = parts.next()?.parse::<u16>().ok().filter(|&p| p > 0)?;
    let ready_raw = parts.next()?;
    let aa_ready = ready_raw == "1";
    let name = parts.next().unwrap_or("Main Phone").trim();
    Some(RelayHostInfo {
        ip: sender_ip.to_string(),
        port,
        aa_ready,
        name: if name.is_empty() {
            "Main Phone".to_string()
        } else {
            name.to_string()
        },
    })
}

pub fn client_handshake(stream: &mut TcpStream, pin: &str) -> Result<(), RelayError> {
    let digest = pin_digest(pin);
    let mut req = [0u8; 40];
    req[..8].copy_from_slice(RELAY_MAGIC);
    req[8..40].copy_from_slice(&digest);
    stream.write_all(&req)?;
    stream.flush()?;

    let mut resp = [0u8; 4];
    stream.read_exact(&mut resp)?;
    if &resp == RESP_OK {
        Ok(())
    } else if &resp == RESP_BAD_PIN {
        Err(RelayError::BadPin)
    } else if &resp == RESP_NO_AA {
        Err(RelayError::NoAaServer)
    } else {
        Err(RelayError::Protocol(format!("unexpected reply {:?}", resp)))
    }
}

pub trait RelayHostCallbacks: Send + Sync + 'static {
    fn log(&self, line: &str);
    fn is_aa_server_running(&self) -> bool;
    fn on_needs_aa_server(&self);
    fn on_client_connected(&self, peer: &str);
    fn on_client_disconnected(&self, peer: &str);
    fn on_bad_pin(&self, peer: &str);
}

pub struct RelayHost {
    running: AtomicBool,
    expected_digest: [u8; 32],
    aa_target_port: u16,
    device_name: String,
    bound_tcp_port: AtomicU16,
    bound_udp_port: AtomicU16,
    active_clients: AtomicUsize,
    threads: std::sync::Mutex<Vec<std::thread::JoinHandle<()>>>,
    callbacks: Arc<dyn RelayHostCallbacks>,
}

impl RelayHost {
    pub fn start(
        pin: &str,
        device_name: impl Into<String>,
        tcp_port: u16,
        udp_port: u16,
        aa_target_port: u16,
        callbacks: Arc<dyn RelayHostCallbacks>,
    ) -> io::Result<Arc<Self>> {
        let tcp_listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, tcp_port)))?;
        tcp_listener.set_nonblocking(true)?;
        let actual_tcp = tcp_listener.local_addr()?.port();

        let udp_socket = UdpSocket::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, udp_port)))?;
        udp_socket.set_read_timeout(Some(Duration::from_millis(50)))?;
        let actual_udp = udp_socket.local_addr()?.port();

        let host = Arc::new(Self {
            running: AtomicBool::new(true),
            expected_digest: pin_digest(pin),
            aa_target_port,
            device_name: device_name.into(),
            bound_tcp_port: AtomicU16::new(actual_tcp),
            bound_udp_port: AtomicU16::new(actual_udp),
            active_clients: AtomicUsize::new(0),
            threads: std::sync::Mutex::new(Vec::new()),
            callbacks,
        });

        host.callbacks.log(&format!(
            "Pocket relay listening tcp=0.0.0.0:{actual_tcp} udp=0.0.0.0:{actual_udp}"
        ));

        let mut handles = Vec::with_capacity(2);
        let udp_host = Arc::clone(&host);
        if let Ok(h) = std::thread::Builder::new()
            .name("RelayHost-udp".to_string())
            .spawn(move || udp_host.udp_loop(udp_socket))
        {
            handles.push(h);
        }

        let tcp_host = Arc::clone(&host);
        if let Ok(h) = std::thread::Builder::new()
            .name("RelayHost-tcp".to_string())
            .spawn(move || tcp_host.accept_loop(tcp_listener))
        {
            handles.push(h);
        }

        *host.threads.lock().unwrap_or_else(|e| e.into_inner()) = handles;
        Ok(host)
    }

    pub fn stop(&self) {
        if self.running.swap(false, Ordering::SeqCst) {
            let udp_port = self.bound_udp_port.load(Ordering::SeqCst);
            if udp_port > 0 {
                if let Ok(poke) = UdpSocket::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))) {
                    let _ =
                        poke.send_to(b"STOP", SocketAddr::from((Ipv4Addr::LOCALHOST, udp_port)));
                }
            }
            let handles =
                std::mem::take(&mut *self.threads.lock().unwrap_or_else(|e| e.into_inner()));
            let cur = std::thread::current().id();
            for h in handles {
                if h.thread().id() != cur {
                    let _ = h.join();
                }
            }
            self.callbacks.log("Pocket relay stopped");
        }
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::SeqCst)
    }

    pub fn is_client_connected(&self) -> bool {
        self.active_clients.load(Ordering::SeqCst) > 0
    }

    pub fn bound_tcp_port(&self) -> u16 {
        self.bound_tcp_port.load(Ordering::SeqCst)
    }

    pub fn bound_udp_port(&self) -> u16 {
        self.bound_udp_port.load(Ordering::SeqCst)
    }

    fn udp_loop(&self, socket: UdpSocket) {
        let mut buf = [0u8; 256];
        while self.running.load(Ordering::SeqCst) {
            match socket.recv_from(&mut buf) {
                Ok((n, src)) => {
                    if buf[..n].starts_with(DISCOVER_REQ) {
                        let reply = format_host_reply(
                            self.bound_tcp_port(),
                            self.callbacks.is_aa_server_running(),
                            &self.device_name,
                        );
                        let _ = socket.send_to(&reply, src);
                    }
                }
                Err(ref e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock
                            | io::ErrorKind::TimedOut
                            | io::ErrorKind::Interrupted
                    ) => {}
                Err(e) => {
                    if self.running.load(Ordering::SeqCst) {
                        self.callbacks.log(&format!("Relay UDP error: {e}"));
                    }
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }

    fn accept_loop(self: &Arc<Self>, listener: TcpListener) {
        while self.running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((stream, addr)) => {
                    let _ = stream.set_nonblocking(false);
                    let me = Arc::clone(self);
                    let peer = addr.ip().to_string();
                    let _ = std::thread::Builder::new()
                        .name("RelayHost-client".to_string())
                        .spawn(move || me.handle_client(stream, &peer));
                }
                Err(ref e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                    ) =>
                {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(e) => {
                    if self.running.load(Ordering::SeqCst) {
                        self.callbacks.log(&format!("Relay TCP accept error: {e}"));
                    }
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }

    fn connect_local_aa(&self) -> Option<TcpStream> {
        let aa_addr = SocketAddr::from((Ipv4Addr::LOCALHOST, self.aa_target_port));
        let mut notified = false;
        for attempt in 0..7 {
            if !self.running.load(Ordering::SeqCst) {
                return None;
            }
            if let Ok(s) = TcpStream::connect_timeout(&aa_addr, Duration::from_millis(800)) {
                let _ = s.set_nodelay(true);
                return Some(s);
            }
            if !notified {
                notified = true;
                self.callbacks.on_needs_aa_server();
            }
            if attempt < 6 {
                std::thread::sleep(Duration::from_millis(400));
            }
        }
        None
    }

    fn handle_client(self: &Arc<Self>, mut client: TcpStream, peer: &str) {
        let _ = client.set_nodelay(true);
        let _ = client.set_read_timeout(Some(Duration::from_secs(4)));

        let mut magic = [0u8; 8];
        if let Err(e) = client.read_exact(&mut magic) {
            self.callbacks
                .log(&format!("Relay handshake read failed from {peer}: {e}"));
            return;
        }
        if &magic == RELAY_PROBE_MAGIC {
            let reply = format_host_reply(
                self.bound_tcp_port(),
                self.callbacks.is_aa_server_running(),
                &self.device_name,
            );
            let _ = client.write_all(&reply);
            let _ = client.flush();
            return;
        }
        if &magic != RELAY_MAGIC {
            self.callbacks.log(&format!("Relay bad magic from {peer}"));
            let _ = client.write_all(RESP_BAD_PIN);
            return;
        }
        let mut got = [0u8; 32];
        if let Err(e) = client.read_exact(&mut got) {
            self.callbacks
                .log(&format!("Relay digest read failed from {peer}: {e}"));
            return;
        }
        if !ct_eq(&self.expected_digest, &got) {
            self.callbacks
                .log(&format!("Relay rejected wrong PIN from {peer}"));
            self.callbacks.on_bad_pin(peer);
            let _ = client.write_all(RESP_BAD_PIN);
            let _ = client.flush();
            return;
        }

        let Some(mut aa) = self.connect_local_aa() else {
            self.callbacks.log(&format!(
                "Relay authenticated {peer}, but 127.0.0.1:{} is not listening",
                self.aa_target_port
            ));
            let _ = client.write_all(RESP_NO_AA);
            let _ = client.flush();
            return;
        };

        if client
            .write_all(RESP_OK)
            .and_then(|_| client.flush())
            .is_err()
        {
            return;
        }
        let _ = client.set_read_timeout(Some(Duration::from_millis(500)));
        let _ = aa.set_read_timeout(Some(Duration::from_millis(500)));

        self.active_clients.fetch_add(1, Ordering::SeqCst);
        self.callbacks.on_client_connected(peer);
        self.callbacks
            .log(&format!("Relay tunnel active for {peer}"));

        let done = Arc::new(AtomicBool::new(false));
        let Ok(mut client_w) = client.try_clone() else {
            self.active_clients.fetch_sub(1, Ordering::SeqCst);
            self.callbacks.on_client_disconnected(peer);
            return;
        };
        let Ok(mut aa_r) = aa.try_clone() else {
            self.active_clients.fetch_sub(1, Ordering::SeqCst);
            self.callbacks.on_client_disconnected(peer);
            return;
        };

        let me_down = Arc::clone(self);
        let done_down = Arc::clone(&done);
        let down = std::thread::Builder::new()
            .name("Relay-aa-to-car".to_string())
            .spawn(move || {
                pump_stream(&mut aa_r, &mut client_w, &me_down.running, &done_down);
                done_down.store(true, Ordering::SeqCst);
                let _ = client_w.shutdown(Shutdown::Both);
                let _ = aa_r.shutdown(Shutdown::Both);
            });

        pump_stream(&mut client, &mut aa, &self.running, &done);
        done.store(true, Ordering::SeqCst);
        let _ = client.shutdown(Shutdown::Both);
        let _ = aa.shutdown(Shutdown::Both);
        if let Ok(h) = down {
            let _ = h.join();
        }

        self.active_clients.fetch_sub(1, Ordering::SeqCst);
        self.callbacks.on_client_disconnected(peer);
        self.callbacks
            .log(&format!("Relay tunnel closed for {peer}"));
    }
}

fn pump_stream(
    src: &mut TcpStream,
    dst: &mut TcpStream,
    host_running: &AtomicBool,
    tunnel_done: &AtomicBool,
) {
    let mut buf = [0u8; 32 * 1024];
    while host_running.load(Ordering::SeqCst) && !tunnel_done.load(Ordering::SeqCst) {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(ref e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::Interrupted
                ) => {}
            Err(_) => break,
        }
    }
}

pub fn discover_relay_host(
    gateway_hint: Option<&str>,
    saved_ip: Option<&str>,
    udp_port: u16,
    timeout_ms: u64,
) -> Option<RelayHostInfo> {
    discover_relay_host_with_tcp_port(gateway_hint, saved_ip, udp_port, RELAY_TCP_PORT, timeout_ms)
}

pub fn discover_relay_host_with_tcp_port(
    gateway_hint: Option<&str>,
    saved_ip: Option<&str>,
    udp_port: u16,
    tcp_fallback_port: u16,
    timeout_ms: u64,
) -> Option<RelayHostInfo> {
    let sock = UdpSocket::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, 0))).ok()?;
    let _ = sock.set_broadcast(true);
    let _ = sock.set_read_timeout(Some(Duration::from_millis(120)));

    let mut targets: Vec<SocketAddr> = Vec::new();
    let mut unicast_ips: Vec<Ipv4Addr> = Vec::new();
    let mut push_ip = |ip: Ipv4Addr, is_unicast: bool| {
        let addr = SocketAddr::from((ip, udp_port));
        if !targets.contains(&addr) {
            targets.push(addr);
        }
        if is_unicast && !ip.is_broadcast() && ip.octets()[3] != 255 && !unicast_ips.contains(&ip) {
            unicast_ips.push(ip);
        }
    };

    if let Some(hints) = gateway_hint {
        for token in hints.split([',', ';', ' ']) {
            if let Ok(ip) = token.trim().parse::<Ipv4Addr>() {
                push_ip(ip, true);
                let oct = ip.octets();
                if oct[3] != 255 {
                    push_ip(Ipv4Addr::new(oct[0], oct[1], oct[2], 255), false);
                }
            }
        }
    }
    if let Some(saved) = saved_ip.and_then(|s| s.trim().parse::<Ipv4Addr>().ok()) {
        push_ip(saved, true);
    }
    push_ip(Ipv4Addr::BROADCAST, false);

    let total_ms = timeout_ms.max(200);
    let deadline = Instant::now() + Duration::from_millis(total_ms);
    let tcp_fallback_at = Instant::now() + Duration::from_millis((total_ms / 2).min(900));
    let mut tcp_probed = false;
    let mut next_probe = Instant::now();
    let mut buf = [0u8; 256];

    while Instant::now() < deadline {
        if Instant::now() >= next_probe {
            for target in &targets {
                let _ = sock.send_to(DISCOVER_REQ, *target);
            }
            next_probe = Instant::now() + Duration::from_millis(350);
        }
        match sock.recv_from(&mut buf) {
            Ok((n, src)) => {
                if let Some(info) = parse_host_reply(&buf[..n], src.ip()) {
                    return Some(info);
                }
            }
            Err(ref e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::Interrupted
                ) => {}
            Err(_) => {}
        }
        if !tcp_probed && tcp_fallback_port > 0 && Instant::now() >= tcp_fallback_at {
            tcp_probed = true;
            for &ip in &unicast_ips {
                if let Some(info) = probe_relay_host_tcp(ip, tcp_fallback_port, 350) {
                    return Some(info);
                }
                if Instant::now() >= deadline {
                    break;
                }
            }
        }
    }
    None
}

fn probe_relay_host_tcp(ip: Ipv4Addr, tcp_port: u16, timeout_ms: u64) -> Option<RelayHostInfo> {
    let addr = SocketAddr::from((ip, tcp_port));
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_millis(timeout_ms)).ok()?;
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_millis(timeout_ms)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(timeout_ms)));
    stream.write_all(RELAY_PROBE_MAGIC).ok()?;
    stream.flush().ok()?;
    let mut buf = [0u8; 256];
    let n = stream.read(&mut buf).ok()?;
    if n == 0 {
        return None;
    }
    parse_host_reply(&buf[..n], IpAddr::V4(ip))
}

// =====================================================================
// Auto-Pilot Reverse Relay (Spare Phone hosts LocalOnlyHotspot + Bridge)
// =====================================================================

pub trait ReverseBridgeCallbacks: Send + Sync + 'static {
    fn log(&self, line: &str);
    fn on_main_phone_connected(&self, peer: &str, local_aa_port: u16);
    fn on_main_phone_disconnected(&self, peer: &str);
    fn on_bad_pin(&self, peer: &str);
}

struct PendingReverseTunnel {
    stream: TcpStream,
    peer: String,
}

/// Runs on the **Spare Phone (Car Dongle)**.
/// Listens on `0.0.0.0:external_port` for the Main Phone's outbound reverse connection
/// over `LocalOnlyHotspot` Wi-Fi, verifies `RAA_REV1 + pin_digest(pin)`, and exposes
/// an ephemeral loopback port `local_aa_port()` that `AaSession` connects to directly.
pub struct ReverseRelayBridge {
    running: AtomicBool,
    expected_digest: [u8; 32],
    external_port: u16,
    local_aa_port: u16,
    connected: AtomicBool,
    pending_tunnel: std::sync::Mutex<Option<PendingReverseTunnel>>,
    threads: std::sync::Mutex<Vec<std::thread::JoinHandle<()>>>,
    callbacks: Arc<dyn ReverseBridgeCallbacks>,
}

impl ReverseRelayBridge {
    pub fn start(
        pin: &str,
        external_port: u16,
        callbacks: Arc<dyn ReverseBridgeCallbacks>,
    ) -> io::Result<Arc<Self>> {
        let ext_listener =
            TcpListener::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, external_port)))?;
        ext_listener.set_nonblocking(true)?;
        let actual_ext = ext_listener.local_addr()?.port();

        let local_listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))?;
        local_listener.set_nonblocking(true)?;
        let actual_local = local_listener.local_addr()?.port();

        let bridge = Arc::new(Self {
            running: AtomicBool::new(true),
            expected_digest: pin_digest(pin),
            external_port: actual_ext,
            local_aa_port: actual_local,
            connected: AtomicBool::new(false),
            pending_tunnel: std::sync::Mutex::new(None),
            threads: std::sync::Mutex::new(Vec::new()),
            callbacks,
        });

        bridge.callbacks.log(&format!(
            "Auto-Pilot reverse bridge listening ext=0.0.0.0:{actual_ext} local=127.0.0.1:{actual_local}"
        ));

        let mut handles = Vec::with_capacity(3);
        let b_ext = Arc::clone(&bridge);
        if let Ok(h) = std::thread::Builder::new()
            .name("ReverseBridge-ext".to_string())
            .spawn(move || b_ext.external_accept_loop(ext_listener))
        {
            handles.push(h);
        }

        let b_loc = Arc::clone(&bridge);
        if let Ok(h) = std::thread::Builder::new()
            .name("ReverseBridge-local".to_string())
            .spawn(move || b_loc.local_accept_loop(local_listener))
        {
            handles.push(h);
        }

        let b_ka = Arc::clone(&bridge);
        if let Ok(h) = std::thread::Builder::new()
            .name("ReverseBridge-keepalive".to_string())
            .spawn(move || b_ka.keepalive_loop())
        {
            handles.push(h);
        }

        *bridge.threads.lock().unwrap_or_else(|e| e.into_inner()) = handles;
        Ok(bridge)
    }

    pub fn stop(&self) {
        if self.running.swap(false, Ordering::SeqCst) {
            if let Some(old) = self
                .pending_tunnel
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take()
            {
                let _ = old.stream.shutdown(Shutdown::Both);
            }
            self.connected.store(false, Ordering::SeqCst);
            let handles =
                std::mem::take(&mut *self.threads.lock().unwrap_or_else(|e| e.into_inner()));
            let cur = std::thread::current().id();
            for h in handles {
                if h.thread().id() != cur {
                    let _ = h.join();
                }
            }
            self.callbacks.log("Auto-Pilot reverse bridge stopped");
        }
    }

    fn keepalive_loop(&self) {
        let mut ticks = 0u32;
        while self.running.load(Ordering::SeqCst) {
            std::thread::sleep(Duration::from_millis(50));
            if !self.running.load(Ordering::SeqCst) {
                break;
            }
            ticks += 1;
            if !ticks.is_multiple_of(80) {
                continue;
            }
            let mut dead_peer: Option<String> = None;
            {
                let mut guard = self
                    .pending_tunnel
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                if let Some(ref mut tun) = *guard {
                    let _ = tun
                        .stream
                        .set_read_timeout(Some(Duration::from_millis(1200)));
                    let _ = tun
                        .stream
                        .set_write_timeout(Some(Duration::from_millis(1200)));
                    let mut pong = [0u8; 4];
                    let ok = tun.stream.write_all(REV_CMD_PING).is_ok()
                        && tun.stream.flush().is_ok()
                        && tun.stream.read_exact(&mut pong).is_ok()
                        && &pong == REV_CMD_PONG;
                    let _ = tun
                        .stream
                        .set_read_timeout(Some(Duration::from_millis(500)));
                    if !ok {
                        let old = guard.take().unwrap();
                        let _ = old.stream.shutdown(Shutdown::Both);
                        dead_peer = Some(old.peer);
                    }
                }
            }
            if let Some(peer) = dead_peer {
                self.connected.store(false, Ordering::SeqCst);
                self.callbacks.on_main_phone_disconnected(&peer);
                self.callbacks.log(&format!(
                    "ReverseBridge standby keepalive lost ({peer}) -- awaiting reconnect"
                ));
            }
        }
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::SeqCst)
    }

    pub fn external_port(&self) -> u16 {
        self.external_port
    }

    pub fn local_aa_port(&self) -> u16 {
        self.local_aa_port
    }

    pub fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    fn external_accept_loop(self: &Arc<Self>, listener: TcpListener) {
        while self.running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((stream, addr)) => {
                    let _ = stream.set_nonblocking(false);
                    let me = Arc::clone(self);
                    let peer = addr.ip().to_string();
                    let _ = std::thread::Builder::new()
                        .name("ReverseBridge-auth".to_string())
                        .spawn(move || me.handle_main_phone(stream, peer));
                }
                Err(ref e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                    ) =>
                {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(e) => {
                    if self.running.load(Ordering::SeqCst) {
                        self.callbacks
                            .log(&format!("ReverseBridge ext accept error: {e}"));
                    }
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }

    fn handle_main_phone(&self, mut stream: TcpStream, peer: String) {
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(Duration::from_secs(4)));

        let mut req = [0u8; 40];
        if let Err(e) = stream.read_exact(&mut req) {
            self.callbacks
                .log(&format!("ReverseBridge handshake read error ({peer}): {e}"));
            return;
        }
        if &req[..8] != REVERSE_MAGIC {
            self.callbacks
                .log(&format!("ReverseBridge bad magic from {peer}"));
            let _ = stream.write_all(RESP_BAD_PIN);
            let _ = stream.flush();
            return;
        }
        let mut got = [0u8; 32];
        got.copy_from_slice(&req[8..40]);
        if !ct_eq(&self.expected_digest, &got) {
            self.callbacks
                .log(&format!("ReverseBridge rejected wrong PIN from {peer}"));
            self.callbacks.on_bad_pin(&peer);
            let _ = stream.write_all(RESP_BAD_PIN);
            let _ = stream.flush();
            return;
        }

        if stream
            .write_all(RESP_OK)
            .and_then(|_| stream.flush())
            .is_err()
        {
            return;
        }
        let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));

        let prev = self
            .pending_tunnel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .replace(PendingReverseTunnel {
                stream,
                peer: peer.clone(),
            });
        if let Some(old) = prev {
            let _ = old.stream.shutdown(Shutdown::Both);
        }
        self.connected.store(true, Ordering::SeqCst);
        self.callbacks
            .on_main_phone_connected(&peer, self.local_aa_port);
        self.callbacks.log(&format!(
            "Main Phone authenticated over Auto-Pilot from {peer} (ready on 127.0.0.1:{})",
            self.local_aa_port
        ));
    }

    fn local_accept_loop(self: &Arc<Self>, listener: TcpListener) {
        while self.running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((aa_client, _)) => {
                    let _ = aa_client.set_nonblocking(false);
                    let me = Arc::clone(self);
                    let _ = std::thread::Builder::new()
                        .name("ReverseBridge-pump".to_string())
                        .spawn(move || {
                            // If Main Phone is momentarily cycling its self-healing standby tunnel,
                            // wait up to 2.0s for a fresh tunnel instead of slamming aa_client shut.
                            let deadline = Instant::now() + Duration::from_secs(2);
                            let mut tunnel_opt = None;
                            while me.running.load(Ordering::SeqCst) {
                                if let Some(t) = me
                                    .pending_tunnel
                                    .lock()
                                    .unwrap_or_else(|e| e.into_inner())
                                    .take()
                                {
                                    tunnel_opt = Some(t);
                                    break;
                                }
                                if Instant::now() >= deadline {
                                    break;
                                }
                                std::thread::sleep(Duration::from_millis(40));
                            }
                            let Some(mut tunnel) = tunnel_opt else {
                                let _ = aa_client.shutdown(Shutdown::Both);
                                return;
                            };
                            let _ = tunnel.stream.set_read_timeout(Some(Duration::from_secs(5)));
                            let _ = tunnel
                                .stream
                                .set_write_timeout(Some(Duration::from_secs(4)));
                            let mut rdy = [0u8; 4];
                            let ok = tunnel.stream.write_all(REV_CMD_OPEN).is_ok()
                                && tunnel.stream.flush().is_ok()
                                && tunnel.stream.read_exact(&mut rdy).is_ok()
                                && &rdy == REV_RESP_RDY;
                            if !ok {
                                me.callbacks.log(&format!(
                                    "ReverseBridge OPEN failed ({}) reply={:?}",
                                    tunnel.peer, rdy
                                ));
                                let _ = aa_client.shutdown(Shutdown::Both);
                                let _ = tunnel.stream.shutdown(Shutdown::Both);
                                me.finish_peer(&tunnel.peer);
                                return;
                            }
                            me.pump_pair(aa_client, tunnel);
                        });
                }
                Err(ref e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                    ) =>
                {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(e) => {
                    if self.running.load(Ordering::SeqCst) {
                        self.callbacks
                            .log(&format!("ReverseBridge local accept error: {e}"));
                    }
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }

    fn pump_pair(&self, mut aa_local: TcpStream, mut tunnel: PendingReverseTunnel) {
        let _ = aa_local.set_nodelay(true);
        let _ = tunnel.stream.set_nodelay(true);
        let _ = aa_local.set_read_timeout(Some(Duration::from_millis(500)));
        let _ = tunnel
            .stream
            .set_read_timeout(Some(Duration::from_millis(500)));

        let peer = tunnel.peer.clone();
        let done = Arc::new(AtomicBool::new(false));
        let (Ok(mut aa_w), Ok(mut tun_r)) = (aa_local.try_clone(), tunnel.stream.try_clone())
        else {
            let _ = aa_local.shutdown(Shutdown::Both);
            let _ = tunnel.stream.shutdown(Shutdown::Both);
            self.finish_peer(&peer);
            return;
        };

        let running_ref = self.running.load(Ordering::SeqCst);
        let _ = running_ref;
        let stop_flag = Arc::new(AtomicBool::new(false));
        let done_up = Arc::clone(&done);
        let stop_up = Arc::clone(&stop_flag);
        let up = std::thread::Builder::new()
            .name("ReverseBridge-up".to_string())
            .spawn(move || {
                pump_stream_until(&mut tun_r, &mut aa_w, &done_up, &stop_up);
                let _ = aa_w.shutdown(Shutdown::Write);
                done_up.store(true, Ordering::SeqCst);
            });

        while self.running.load(Ordering::SeqCst) && !done.load(Ordering::SeqCst) {
            let mut buf = [0u8; 32 * 1024];
            match aa_local.read(&mut buf) {
                Ok(0) => {
                    let _ = tunnel.stream.shutdown(Shutdown::Write);
                    break;
                }
                Ok(n) => {
                    if tunnel.stream.write_all(&buf[..n]).is_err() {
                        done.store(true, Ordering::SeqCst);
                        break;
                    }
                }
                Err(ref e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock
                            | io::ErrorKind::TimedOut
                            | io::ErrorKind::Interrupted
                    ) => {}
                Err(_) => {
                    done.store(true, Ordering::SeqCst);
                    break;
                }
            }
        }
        if !self.running.load(Ordering::SeqCst) {
            stop_flag.store(true, Ordering::SeqCst);
            done.store(true, Ordering::SeqCst);
            let _ = aa_local.shutdown(Shutdown::Both);
            let _ = tunnel.stream.shutdown(Shutdown::Both);
        }
        if let Ok(h) = up {
            let _ = h.join();
        }
        stop_flag.store(true, Ordering::SeqCst);
        done.store(true, Ordering::SeqCst);
        let _ = aa_local.shutdown(Shutdown::Both);
        let _ = tunnel.stream.shutdown(Shutdown::Both);
        self.finish_peer(&peer);
    }

    fn finish_peer(&self, peer: &str) {
        let has_next = self
            .pending_tunnel
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_some();
        if !has_next {
            self.connected.store(false, Ordering::SeqCst);
        }
        self.callbacks.on_main_phone_disconnected(peer);
        self.callbacks
            .log(&format!("ReverseBridge tunnel closed ({peer})"));
    }
}

fn pump_stream_until(
    src: &mut TcpStream,
    dst: &mut TcpStream,
    done: &AtomicBool,
    stop: &AtomicBool,
) {
    let mut buf = [0u8; 32 * 1024];
    while !done.load(Ordering::SeqCst) && !stop.load(Ordering::SeqCst) {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(ref e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::Interrupted
                ) => {}
            Err(_) => break,
        }
    }
}

/// Runs on the **Main Phone (Pocket Phone)**.
/// Sends `RAA_REV1 + pin_digest(pin)` over the pre-connected Wi-Fi-bound `stream`,
/// answers `PING`/`PONG` keepalives while standby, and lazily opens `127.0.0.1:aa_target_port`
/// the exact instant the Spare Phone sends `OPEN` (preventing AA idle timeouts).
pub fn run_reverse_client(
    stream: TcpStream,
    pin: &str,
    aa_target_port: u16,
    running: Arc<AtomicBool>,
    log: impl Fn(&str),
) -> Result<(), RelayError> {
    run_reverse_client_with_needs_aa(stream, pin, aa_target_port, running, || {}, log)
}

pub fn run_reverse_client_with_needs_aa(
    mut stream: TcpStream,
    pin: &str,
    aa_target_port: u16,
    running: Arc<AtomicBool>,
    on_needs_aa: impl Fn(),
    log: impl Fn(&str),
) -> Result<(), RelayError> {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(4)));

    let digest = pin_digest(pin);
    let mut req = [0u8; 40];
    req[..8].copy_from_slice(REVERSE_MAGIC);
    req[8..40].copy_from_slice(&digest);
    stream.write_all(&req)?;
    stream.flush()?;

    let mut resp = [0u8; 4];
    stream.read_exact(&mut resp)?;
    if &resp == RESP_BAD_PIN {
        return Err(RelayError::BadPin);
    }
    if &resp != RESP_OK {
        return Err(RelayError::Protocol(format!(
            "unexpected reverse reply {:?}",
            resp
        )));
    }

    log("Auto-Pilot reverse tunnel authenticated -- standing by for car AA open");
    let _ = stream.set_read_timeout(Some(Duration::from_millis(400)));
    let mut cmd = [0u8; 4];
    let mut cmd_filled = 0usize;
    let mut opened = false;
    while running.load(Ordering::SeqCst) {
        match stream.read(&mut cmd[cmd_filled..]) {
            Ok(0) => return Ok(()),
            Ok(n) => {
                cmd_filled += n;
                if cmd_filled < 4 {
                    continue;
                }
                cmd_filled = 0;
                if &cmd == REV_CMD_PING {
                    stream.write_all(REV_CMD_PONG)?;
                    stream.flush()?;
                } else if &cmd == REV_CMD_OPEN {
                    opened = true;
                    break;
                } else {
                    return Err(RelayError::Protocol(format!(
                        "unexpected reverse command {:?}",
                        cmd
                    )));
                }
            }
            Err(ref e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::Interrupted
                ) => {}
            Err(e) => return Err(RelayError::Io(e)),
        }
    }
    if !opened || !running.load(Ordering::SeqCst) {
        return Ok(());
    }

    let aa_addr = SocketAddr::from((Ipv4Addr::LOCALHOST, aa_target_port));
    let mut aa_opt: Option<TcpStream> = None;
    let mut notified = false;
    for attempt in 0..8 {
        if !running.load(Ordering::SeqCst) {
            return Ok(());
        }
        if let Ok(s) = TcpStream::connect_timeout(&aa_addr, Duration::from_millis(800)) {
            aa_opt = Some(s);
            break;
        }
        if !notified {
            notified = true;
            on_needs_aa();
        }
        if attempt < 7 {
            std::thread::sleep(Duration::from_millis(400));
        }
    }
    let Some(mut aa) = aa_opt else {
        let _ = stream.write_all(RESP_NO_AA);
        let _ = stream.flush();
        return Err(RelayError::NoAaServer);
    };

    let _ = aa.set_nodelay(true);
    let _ = aa.set_read_timeout(Some(Duration::from_millis(500)));
    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
    stream.write_all(REV_RESP_RDY)?;
    stream.flush()?;

    log("Auto-Pilot reverse tunnel connected to local AA server");

    let done = Arc::new(AtomicBool::new(false));
    let mut stream_w = stream.try_clone()?;
    let mut aa_r = aa.try_clone()?;
    let run_down = Arc::clone(&running);
    let done_down = Arc::clone(&done);
    let down = std::thread::Builder::new()
        .name("ReverseClient-aa-to-dongle".to_string())
        .spawn(move || {
            pump_stream(&mut aa_r, &mut stream_w, &run_down, &done_down);
            let _ = stream_w.shutdown(Shutdown::Write);
            done_down.store(true, Ordering::SeqCst);
        });

    pump_stream(&mut stream, &mut aa, &running, &done);
    let _ = aa.shutdown(Shutdown::Write);
    if !running.load(Ordering::SeqCst) {
        done.store(true, Ordering::SeqCst);
        let _ = stream.shutdown(Shutdown::Both);
        let _ = aa.shutdown(Shutdown::Both);
    }
    if let Ok(h) = down {
        let _ = h.join();
    }
    done.store(true, Ordering::SeqCst);
    let _ = stream.shutdown(Shutdown::Both);
    let _ = aa.shutdown(Shutdown::Both);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    #[derive(Default)]
    struct FakeRelayCallbacks {
        aa_running: AtomicBool,
        needs_aa: AtomicUsize,
        connected: Mutex<Vec<String>>,
        disconnected: Mutex<Vec<String>>,
        bad_pins: Mutex<Vec<String>>,
    }

    impl RelayHostCallbacks for FakeRelayCallbacks {
        fn log(&self, _line: &str) {}
        fn is_aa_server_running(&self) -> bool {
            self.aa_running.load(Ordering::SeqCst)
        }
        fn on_needs_aa_server(&self) {
            self.needs_aa.fetch_add(1, Ordering::SeqCst);
        }
        fn on_client_connected(&self, peer: &str) {
            self.connected.lock().unwrap().push(peer.to_string());
        }
        fn on_client_disconnected(&self, peer: &str) {
            self.disconnected.lock().unwrap().push(peer.to_string());
        }
        fn on_bad_pin(&self, peer: &str) {
            self.bad_pins.lock().unwrap().push(peer.to_string());
        }
    }

    #[test]
    fn pin_digest_and_ct_eq() {
        let a = pin_digest("1234");
        let b = pin_digest(" 1234 ");
        let c = pin_digest("9999");
        assert!(ct_eq(&a, &b));
        assert!(!ct_eq(&a, &c));
    }

    #[test]
    fn host_reply_format_and_parse() {
        let raw = format_host_reply(18527, true, "Pixel|Main\nPhone");
        let parsed = parse_host_reply(&raw, IpAddr::V4(Ipv4Addr::new(192, 168, 43, 1))).unwrap();
        assert_eq!(parsed.ip, "192.168.43.1");
        assert_eq!(parsed.port, 18527);
        assert!(parsed.aa_ready);
        assert_eq!(parsed.name, "Pixel Main Phone");
        assert!(parse_host_reply(b"BAD", IpAddr::V4(Ipv4Addr::LOCALHOST)).is_none());
    }

    #[test]
    fn relay_host_valid_pin_tunnels_bytes() {
        let echo_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let aa_port = echo_listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            if let Ok((mut s, _)) = echo_listener.accept() {
                let mut buf = [0u8; 64];
                if let Ok(n) = s.read(&mut buf) {
                    let _ = s.write_all(&buf[..n]);
                    let _ = s.flush();
                }
            }
        });

        let cb = Arc::new(FakeRelayCallbacks::default());
        cb.aa_running.store(true, Ordering::SeqCst);
        let host =
            RelayHost::start("4821", "Main Phone", 0, 0, aa_port, Arc::clone(&cb) as _).unwrap();

        let mut client = TcpStream::connect(SocketAddr::from((
            Ipv4Addr::LOCALHOST,
            host.bound_tcp_port(),
        )))
        .unwrap();
        client_handshake(&mut client, "4821").unwrap();
        client.write_all(b"ping-aa-tunnel").unwrap();
        client.flush().unwrap();

        let mut reply = [0u8; 14];
        client.read_exact(&mut reply).unwrap();
        assert_eq!(&reply, b"ping-aa-tunnel");

        drop(client);
        std::thread::sleep(Duration::from_millis(80));
        host.stop();
        assert_eq!(cb.connected.lock().unwrap().len(), 1);
    }

    #[test]
    fn relay_host_rejects_bad_pin() {
        let cb = Arc::new(FakeRelayCallbacks::default());
        let host = RelayHost::start("4821", "Main", 0, 0, 1, Arc::clone(&cb) as _).unwrap();
        let mut client = TcpStream::connect(SocketAddr::from((
            Ipv4Addr::LOCALHOST,
            host.bound_tcp_port(),
        )))
        .unwrap();
        let err = client_handshake(&mut client, "0000").unwrap_err();
        assert!(matches!(err, RelayError::BadPin));
        host.stop();
        assert_eq!(cb.bad_pins.lock().unwrap().len(), 1);
    }

    #[test]
    fn relay_host_reports_no_aa_server() {
        let tmp = TcpListener::bind("127.0.0.1:0").unwrap();
        let unused_port = tmp.local_addr().unwrap().port();
        drop(tmp);

        let cb = Arc::new(FakeRelayCallbacks::default());
        let host =
            RelayHost::start("4821", "Main", 0, 0, unused_port, Arc::clone(&cb) as _).unwrap();
        let mut client = TcpStream::connect(SocketAddr::from((
            Ipv4Addr::LOCALHOST,
            host.bound_tcp_port(),
        )))
        .unwrap();
        let err = client_handshake(&mut client, "4821").unwrap_err();
        assert!(matches!(err, RelayError::NoAaServer));
        assert!(cb.needs_aa.load(Ordering::SeqCst) >= 1);
        host.stop();
    }

    #[test]
    fn relay_udp_discovery_finds_host_on_loopback() {
        let cb = Arc::new(FakeRelayCallbacks::default());
        cb.aa_running.store(true, Ordering::SeqCst);
        let host = RelayHost::start("7777", "PocketPixel", 0, 0, 5277, cb).unwrap();
        let info =
            discover_relay_host(Some("127.0.0.1"), None, host.bound_udp_port(), 1_500).unwrap();
        assert_eq!(info.port, host.bound_tcp_port());
        assert!(info.aa_ready);
        assert_eq!(info.name, "PocketPixel");
        host.stop();
    }

    #[derive(Default)]
    struct FakeReverseCallbacks {
        connected: Mutex<Vec<(String, u16)>>,
        disconnected: Mutex<Vec<String>>,
        bad_pins: Mutex<Vec<String>>,
    }

    impl ReverseBridgeCallbacks for FakeReverseCallbacks {
        fn log(&self, _line: &str) {}
        fn on_main_phone_connected(&self, peer: &str, local_aa_port: u16) {
            self.connected
                .lock()
                .unwrap()
                .push((peer.to_string(), local_aa_port));
        }
        fn on_main_phone_disconnected(&self, peer: &str) {
            self.disconnected.lock().unwrap().push(peer.to_string());
        }
        fn on_bad_pin(&self, peer: &str) {
            self.bad_pins.lock().unwrap().push(peer.to_string());
        }
    }

    #[test]
    fn reverse_bridge_tunnels_valid_pin_and_rejects_bad_pin() {
        let echo_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let aa_port = echo_listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            if let Ok((mut s, _)) = echo_listener.accept() {
                let mut buf = [0u8; 64];
                if let Ok(n) = s.read(&mut buf) {
                    let _ = s.write_all(&buf[..n]);
                    let _ = s.flush();
                }
            }
        });

        let cb = Arc::new(FakeReverseCallbacks::default());
        let bridge = ReverseRelayBridge::start("2468", 0, Arc::clone(&cb) as _).unwrap();
        let ext_addr = SocketAddr::from((Ipv4Addr::LOCALHOST, bridge.external_port()));

        // Wrong PIN rejected
        let bad_sock = TcpStream::connect(ext_addr).unwrap();
        let bad_res = run_reverse_client(
            bad_sock,
            "9999",
            aa_port,
            Arc::new(AtomicBool::new(true)),
            |_| {},
        );
        assert!(matches!(bad_res, Err(RelayError::BadPin)));
        assert_eq!(cb.bad_pins.lock().unwrap().len(), 1);

        // Valid PIN connects & tunnels bytes through bridge.local_aa_port()
        let ok_sock = TcpStream::connect(ext_addr).unwrap();
        let running = Arc::new(AtomicBool::new(true));
        let run_c = Arc::clone(&running);
        let client_thread =
            std::thread::spawn(move || run_reverse_client(ok_sock, "2468", aa_port, run_c, |_| {}));

        let deadline = Instant::now() + Duration::from_secs(2);
        while !bridge.is_connected() && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(bridge.is_connected());

        let mut local_aa = TcpStream::connect(SocketAddr::from((
            Ipv4Addr::LOCALHOST,
            bridge.local_aa_port(),
        )))
        .unwrap();
        local_aa.write_all(b"autoforge-rev").unwrap();
        local_aa.flush().unwrap();
        let mut reply = [0u8; 13];
        local_aa.read_exact(&mut reply).unwrap();
        assert_eq!(&reply, b"autoforge-rev");

        running.store(false, Ordering::SeqCst);
        drop(local_aa);
        let _ = client_thread.join();
        bridge.stop();
        assert!(!bridge.is_running());
        assert_eq!(cb.connected.lock().unwrap().len(), 1);
    }

    #[test]
    fn pin_digest_hex_is_64_lowercase_hex_chars() {
        let hex = pin_digest_hex("1234");
        assert_eq!(hex.len(), 64);
        assert!(hex
            .chars()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
        assert_eq!(hex, pin_digest_hex(" 1234 "));
        assert_ne!(hex, pin_digest_hex("5678"));
    }

    #[test]
    fn stress_relay_host_rapid_restart_25x_same_ports() {
        // Reserve two free ports once, then restart RelayHost 25x with 0ms sleep.
        let tmp_tcp = TcpListener::bind("127.0.0.1:0").unwrap();
        let tcp_port = tmp_tcp.local_addr().unwrap().port();
        let tmp_udp = UdpSocket::bind("127.0.0.1:0").unwrap();
        let udp_port = tmp_udp.local_addr().unwrap().port();
        drop(tmp_tcp);
        drop(tmp_udp);

        for i in 0..25 {
            let cb = Arc::new(FakeRelayCallbacks::default());
            let host = RelayHost::start("4821", format!("Main-{i}"), tcp_port, udp_port, 5277, cb)
                .unwrap_or_else(|e| panic!("restart #{i} failed (EADDRINUSE regression): {e}"));
            host.stop();
        }
    }

    #[test]
    fn stress_reverse_bridge_rapid_restart_25x_same_port() {
        let tmp = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = tmp.local_addr().unwrap().port();
        drop(tmp);

        for i in 0..25 {
            let cb = Arc::new(FakeReverseCallbacks::default());
            let bridge = ReverseRelayBridge::start("2468", port, cb)
                .unwrap_or_else(|e| panic!("reverse restart #{i} failed: {e}"));
            bridge.stop();
        }
    }

    #[test]
    fn discover_relay_host_falls_back_to_tcp_when_udp_blocked() {
        let cb = Arc::new(FakeRelayCallbacks::default());
        cb.aa_running.store(true, Ordering::SeqCst);
        let host = RelayHost::start("7777", "Samsung-Main", 0, 0, 5277, cb).unwrap();

        // Point UDP at an unused port (simulating a hotspot firewall dropping UDP),
        // while TCP fallback points at the real RelayHost TCP port.
        let dead_udp = UdpSocket::bind("127.0.0.1:0").unwrap();
        let blocked_udp_port = dead_udp.local_addr().unwrap().port();

        let info = discover_relay_host_with_tcp_port(
            Some("127.0.0.1"),
            None,
            blocked_udp_port,
            host.bound_tcp_port(),
            1_200,
        )
        .expect("TCP RAA_PRB1 fallback must discover host even when UDP is blocked");
        assert_eq!(info.port, host.bound_tcp_port());
        assert!(info.aa_ready);
        assert_eq!(info.name, "Samsung-Main");
        drop(dead_udp);
        host.stop();
    }

    #[test]
    fn stress_reverse_bridge_lazy_open_and_multi_session_throughput() {
        let aa_connects = Arc::new(AtomicUsize::new(0));
        let aa_connects_srv = Arc::clone(&aa_connects);
        let echo_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let aa_port = echo_listener.local_addr().unwrap().port();
        let srv_stop = Arc::new(AtomicBool::new(false));
        let srv_stop_c = Arc::clone(&srv_stop);
        echo_listener.set_nonblocking(true).unwrap();
        let srv = std::thread::spawn(move || {
            while !srv_stop_c.load(Ordering::SeqCst) {
                match echo_listener.accept() {
                    Ok((mut s, _)) => {
                        let _ = s.set_nonblocking(false);
                        aa_connects_srv.fetch_add(1, Ordering::SeqCst);
                        let _ = s.set_read_timeout(Some(Duration::from_secs(3)));
                        let mut buf = [0u8; 32 * 1024];
                        loop {
                            match s.read(&mut buf) {
                                Ok(0) | Err(_) => break,
                                Ok(n) => {
                                    if s.write_all(&buf[..n]).is_err() {
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    Err(ref e) if e.kind() == io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(10));
                    }
                    Err(_) => break,
                }
            }
        });

        let cb = Arc::new(FakeReverseCallbacks::default());
        let bridge = ReverseRelayBridge::start("9191", 0, Arc::clone(&cb) as _).unwrap();
        let ext_addr = SocketAddr::from((Ipv4Addr::LOCALHOST, bridge.external_port()));

        // Run 3 sequential sessions through the same bridge, pumping 128 KiB each.
        for session_idx in 0..3u8 {
            let sock = TcpStream::connect(ext_addr).unwrap();
            let running = Arc::new(AtomicBool::new(true));
            let run_c = Arc::clone(&running);
            let client_t = std::thread::spawn(move || {
                run_reverse_client(sock, "9191", aa_port, run_c, |_| {})
            });

            let deadline = Instant::now() + Duration::from_secs(2);
            while !bridge.is_connected() && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(10));
            }
            assert!(bridge.is_connected());

            // Verify lazy AA connect: Main Phone MUST NOT touch AA server while standing by!
            std::thread::sleep(Duration::from_millis(80));
            assert_eq!(
                aa_connects.load(Ordering::SeqCst),
                session_idx as usize,
                "AA server must stay untouched during idle standby"
            );

            // Now Spare Phone's CarSession opens AA -> triggers OPEN -> connects lazily -> pumps 128 KiB.
            let mut local_aa = TcpStream::connect(SocketAddr::from((
                Ipv4Addr::LOCALHOST,
                bridge.local_aa_port(),
            )))
            .unwrap();
            local_aa
                .set_read_timeout(Some(Duration::from_secs(4)))
                .unwrap();

            let payload: Vec<u8> = (0..131_072usize)
                .map(|i| ((i.wrapping_mul(31) + session_idx as usize) & 0xff) as u8)
                .collect();
            let mut w_stream = local_aa.try_clone().unwrap();
            let payload_send = payload.clone();
            let writer = std::thread::spawn(move || {
                w_stream.write_all(&payload_send).unwrap();
                w_stream.flush().unwrap();
                let _ = w_stream.shutdown(Shutdown::Write);
            });

            let mut received = vec![0u8; payload.len()];
            local_aa.read_exact(&mut received).unwrap();
            writer.join().unwrap();
            assert_eq!(
                received, payload,
                "byte corruption in session {session_idx}"
            );

            drop(local_aa);
            let res = client_t.join().unwrap();
            assert!(res.is_ok(), "client session {session_idx} failed: {res:?}");
            assert_eq!(
                aa_connects.load(Ordering::SeqCst),
                (session_idx + 1) as usize
            );
        }

        srv_stop.store(true, Ordering::SeqCst);
        let _ = srv.join();
        bridge.stop();
    }

    #[test]
    fn reverse_bridge_waits_for_reconnecting_main_phone() {
        let aa_listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
        let aa_port = aa_listener.local_addr().unwrap().port();
        let aa_srv = std::thread::spawn(move || {
            if let Ok((mut s, _)) = aa_listener.accept() {
                let mut buf = [0u8; 16];
                if let Ok(n) = s.read(&mut buf) {
                    let _ = s.write_all(&buf[..n]);
                    let _ = s.flush();
                }
            }
        });

        let cb = Arc::new(FakeReverseCallbacks::default());
        let bridge = ReverseRelayBridge::start("5544", 0, Arc::clone(&cb) as _).unwrap();
        let ext_addr = SocketAddr::from((Ipv4Addr::LOCALHOST, bridge.external_port()));

        // Local AA client connects 200ms BEFORE Main Phone finishes reconnecting its standby tunnel!
        let local_port = bridge.local_aa_port();
        let client_t = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(200));
            let sock = TcpStream::connect(ext_addr).unwrap();
            let running = Arc::new(AtomicBool::new(true));
            run_reverse_client(sock, "5544", aa_port, running, |_| {})
        });

        let mut local_aa =
            TcpStream::connect(SocketAddr::from((Ipv4Addr::LOCALHOST, local_port))).unwrap();
        local_aa
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        local_aa.write_all(b"HELLO_AA").unwrap();
        local_aa.flush().unwrap();
        let mut resp = [0u8; 8];
        local_aa.read_exact(&mut resp).unwrap();
        assert_eq!(&resp, b"HELLO_AA");

        drop(local_aa);
        let _ = client_t.join();
        let _ = aa_srv.join();
        bridge.stop();
    }
}
