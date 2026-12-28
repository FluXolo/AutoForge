//! Standard Wireless Android Auto Bluetooth RFCOMM head-unit responder & TCP acceptor
//! (`4de17a00-52cb-11e6-bdf4-0800200c9a66`, AAP TCP port `5288`).
//!
//! Turns a Spare Phone (Car Dongle) into a standards-compliant Wireless Android Auto adapter:
//! any Android phone running native Wireless Android Auto OR standalone BetterAuto pairs over
//! Bluetooth, completes the RFCOMM Wi-Fi bootstrap handshake, joins the dongle's local Wi-Fi,
//! and opens TCP to port `5288`. `WirelessAaAcceptor` splices that accepted TCP stream to a
//! loopback port where `AaSession` runs the head-unit AAP/TLSv1.2 receiver — zero companion app
//! required on the main or passenger phone!

use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::protobuf::{parse_fields, ProtobufWriter};

/// Official Android Auto Wireless RFCOMM Service UUID.
pub const WIRELESS_AA_BT_UUID: &str = "4de17a00-52cb-11e6-bdf4-0800200c9a66";
/// Default Wireless Android Auto head-unit TCP port.
pub const WIRELESS_AA_TCP_PORT: u16 = 5288;

/// `aap_protobuf.aaw.MessageId` wire values.
pub const MSG_WIFI_START_REQUEST: u16 = 1;
pub const MSG_WIFI_INFO_REQUEST: u16 = 2;
pub const MSG_WIFI_INFO_RESPONSE: u16 = 3;
pub const MSG_WIFI_VERSION_REQUEST: u16 = 4;
pub const MSG_WIFI_VERSION_RESPONSE: u16 = 5;
pub const MSG_WIFI_CONNECTION_STATUS: u16 = 6;
pub const MSG_WIFI_START_RESPONSE: u16 = 7;
pub const MSG_WIFI_PING_REQUEST: u16 = 8;
pub const MSG_WIFI_PING_RESPONSE: u16 = 9;

/// `aap_protobuf.aaw.Status`
pub const STATUS_SUCCESS: i32 = 0;

/// `aap_protobuf.aaw.WifiSecurityMode` (bit-flag enum used in RFCOMM `WifiInfoResponse`)
pub const SECURITY_OPEN: i32 = 1;
pub const SECURITY_WPA2_PERSONAL: i32 = 8;
pub const SECURITY_WPA2_WPA3_PERSONAL: i32 = 40;

/// `aap_protobuf.service.wifiprojection.message.AccessPointType`
pub const AP_TYPE_STATIC: i32 = 0;
pub const AP_TYPE_DYNAMIC: i32 = 1;

/// Configuration advertised by the Spare Phone RFCOMM responder.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WirelessDongleProfile {
    pub ip_address: String,
    pub port: u16,
    pub ssid: String,
    pub password: String,
    pub bssid: String,
    pub security_mode: i32,
    pub is_5ghz: bool,
}

/// Frames a Wireless AA RFCOMM message as `[u16 BE length][u16 BE msg_id][protobuf]`.
pub fn encode_rfcomm_frame(msg_id: u16, payload: &[u8]) -> Vec<u8> {
    let len = payload.len().min(u16::MAX as usize) as u16;
    let mut out = Vec::with_capacity(4 + len as usize);
    out.extend_from_slice(&len.to_be_bytes());
    out.extend_from_slice(&msg_id.to_be_bytes());
    out.extend_from_slice(&payload[..len as usize]);
    out
}

/// Decodes one `[u16 BE length][u16 BE msg_id][protobuf]` frame if complete.
pub fn decode_rfcomm_frame(buf: &[u8]) -> Option<(u16, &[u8], usize)> {
    if buf.len() < 4 {
        return None;
    }
    let len = u16::from_be_bytes([buf[0], buf[1]]) as usize;
    let msg_id = u16::from_be_bytes([buf[2], buf[3]]);
    let total = 4 + len;
    if buf.len() < total {
        return None;
    }
    Some((msg_id, &buf[4..total], total))
}

/// Encodes `WifiVersionRequest` (`major=1, minor=0` for universal v1–v4 AA + BetterAuto compatibility).
pub fn build_wifi_version_request(is_5ghz: bool) -> Vec<u8> {
    let channel_type = if is_5ghz { 0 } else { 1 };
    let car_info = ProtobufWriter::new()
        .string(1, "AutoForge")
        .string(2, "WirelessDongle")
        .string(3, "2026")
        .string(5, "AutoForge")
        .string(6, "AutoForge Wireless AA")
        .build();
    let payload = ProtobufWriter::new()
        .int(1, 1)
        .int(2, 0)
        .int(3, channel_type)
        .message(5, &car_info)
        .build();
    encode_rfcomm_frame(MSG_WIFI_VERSION_REQUEST, &payload)
}

/// Encodes `WifiStartRequest { ip_address = 1, port = 2 }`.
pub fn build_wifi_start_request(ip_address: &str, port: u16) -> Vec<u8> {
    let payload = ProtobufWriter::new()
        .string(1, ip_address)
        .int(2, port as i32)
        .build();
    encode_rfcomm_frame(MSG_WIFI_START_REQUEST, &payload)
}

/// Encodes `WifiStartResponse { ip_address = 1, port = 2, status = 3 }`.
pub fn build_wifi_start_response(ip_address: &str, port: u16, status: i32) -> Vec<u8> {
    let payload = ProtobufWriter::new()
        .string(1, ip_address)
        .int(2, port as i32)
        .int(3, status)
        .build();
    encode_rfcomm_frame(MSG_WIFI_START_RESPONSE, &payload)
}

/// Encodes `WifiInfoResponse { ssid = 1, password = 2, bssid = 3, security_mode = 4, ap_type = 5 }`.
pub fn build_wifi_info_response(profile: &WirelessDongleProfile) -> Vec<u8> {
    let mut w = ProtobufWriter::new()
        .string(1, &profile.ssid)
        .string(2, &profile.password);
    if !profile.bssid.is_empty() {
        w = w.string(3, &profile.bssid);
    }
    let sec = if profile.security_mode > 0 {
        profile.security_mode
    } else if profile.password.is_empty() {
        SECURITY_OPEN
    } else {
        SECURITY_WPA2_PERSONAL
    };
    let payload = w.int(4, sec).int(5, AP_TYPE_DYNAMIC).build();
    encode_rfcomm_frame(MSG_WIFI_INFO_RESPONSE, &payload)
}

/// Outcome of processing one incoming phone RFCOMM frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RfcommStepResult {
    /// Zero or more framed RFCOMM messages to send back immediately.
    pub replies: Vec<Vec<u8>>,
    /// Human-readable event description for diagnostic logs.
    pub event: String,
    /// `Some(status_code)` when phone reports `WIFI_CONNECTION_STATUS`.
    pub connection_status: Option<i32>,
}

/// Stateless/pure step function handling any phone RFCOMM message in the Wireless AA bootstrap.
pub fn handle_phone_rfcomm_message(
    profile: &WirelessDongleProfile,
    msg_id: u16,
    payload: &[u8],
) -> RfcommStepResult {
    match msg_id {
        MSG_WIFI_VERSION_RESPONSE => {
            // Phone answered our WifiVersionRequest -> immediately send WifiStartRequest(ip, port).
            let start = build_wifi_start_request(&profile.ip_address, profile.port);
            RfcommStepResult {
                replies: vec![start],
                event: format!(
                    "version accepted -> sent WifiStartRequest({}:{})",
                    profile.ip_address, profile.port
                ),
                connection_status: None,
            }
        }
        MSG_WIFI_INFO_REQUEST => {
            let info = build_wifi_info_response(profile);
            RfcommStepResult {
                replies: vec![info],
                event: format!(
                    "WifiInfoRequest -> sent credentials for SSID '{}'",
                    profile.ssid
                ),
                connection_status: None,
            }
        }
        MSG_WIFI_START_REQUEST => {
            // Phone initiated start (v2+/v4+ Google receiver stack): answer with WifiStartResponse + IP/port.
            let resp = build_wifi_start_response(&profile.ip_address, profile.port, STATUS_SUCCESS);
            RfcommStepResult {
                replies: vec![resp],
                event: format!(
                    "phone WifiStartRequest -> sent WifiStartResponse({}:{})",
                    profile.ip_address, profile.port
                ),
                connection_status: None,
            }
        }
        MSG_WIFI_START_RESPONSE => RfcommStepResult {
            replies: Vec::new(),
            event: "phone acknowledged WifiStartRequest".to_string(),
            connection_status: None,
        },
        MSG_WIFI_PING_REQUEST => {
            let pong = encode_rfcomm_frame(MSG_WIFI_PING_RESPONSE, payload);
            RfcommStepResult {
                replies: vec![pong],
                event: "ping -> pong".to_string(),
                connection_status: None,
            }
        }
        MSG_WIFI_PING_RESPONSE => RfcommStepResult {
            replies: Vec::new(),
            event: "pong received".to_string(),
            connection_status: None,
        },
        MSG_WIFI_CONNECTION_STATUS => {
            let status = parse_fields(payload)
                .ok()
                .and_then(|fs| {
                    fs.into_iter()
                        .find(|f| f.number == 1)
                        .map(|f| f.varint as i32)
                })
                .unwrap_or(-99);
            RfcommStepResult {
                replies: Vec::new(),
                event: format!("phone reported WifiConnectionStatus={status}"),
                connection_status: Some(status),
            }
        }
        other => RfcommStepResult {
            replies: Vec::new(),
            event: format!("ignored RFCOMM msg_id={other} ({}B)", payload.len()),
            connection_status: None,
        },
    }
}

pub trait WirelessAaAcceptorCallbacks: Send + Sync + 'static {
    fn log(&self, line: &str);
    fn on_phone_connected(&self, peer: &str, local_aa_port: u16);
    fn on_phone_disconnected(&self, peer: &str);
}

/// Spare-Phone TCP acceptor for standard Wireless Android Auto phones.
///
/// Binds `0.0.0.0:listen_port` (typically `5288`) for incoming native Wireless AA / BetterAuto
/// TCP connections AND a loopback `127.0.0.1:<ephemeral>` port for local `AaSessionProbe`.
/// When a Wireless AA phone connects on `5288`, `on_phone_connected` fires with `local_aa_port`;
/// `AaSessionProbe` connects to `127.0.0.1:<local_aa_port>` and both TCP streams are spliced at
/// wire speed with `TCP_NODELAY`.
pub struct WirelessAaAcceptor {
    running: Arc<AtomicBool>,
    connected: Arc<AtomicBool>,
    listen_port: AtomicU16,
    local_aa_port: AtomicU16,
    pending_phone: Arc<Mutex<Option<(TcpStream, String)>>>,
    callbacks: Arc<dyn WirelessAaAcceptorCallbacks>,
    threads: Mutex<Vec<std::thread::JoinHandle<()>>>,
}

impl WirelessAaAcceptor {
    pub fn start(
        listen_port: u16,
        callbacks: Arc<dyn WirelessAaAcceptorCallbacks>,
    ) -> io::Result<Arc<Self>> {
        let ext_listener =
            TcpListener::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, listen_port)))?;
        ext_listener.set_nonblocking(true)?;
        let actual_ext = ext_listener.local_addr()?.port();

        let local_listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))?;
        local_listener.set_nonblocking(true)?;
        let actual_local = local_listener.local_addr()?.port();

        let acc = Arc::new(Self {
            running: Arc::new(AtomicBool::new(true)),
            connected: Arc::new(AtomicBool::new(false)),
            listen_port: AtomicU16::new(actual_ext),
            local_aa_port: AtomicU16::new(actual_local),
            pending_phone: Arc::new(Mutex::new(None)),
            callbacks,
            threads: Mutex::new(Vec::new()),
        });

        acc.callbacks.log(&format!(
            "WirelessAaAcceptor listening on 0.0.0.0:{actual_ext} -> loopback 127.0.0.1:{actual_local}"
        ));

        let mut handles = Vec::with_capacity(2);
        let a1 = Arc::clone(&acc);
        if let Ok(h) = std::thread::Builder::new()
            .name("WAA-ext-accept".to_string())
            .spawn(move || a1.external_accept_loop(ext_listener))
        {
            handles.push(h);
        }

        let a2 = Arc::clone(&acc);
        if let Ok(h) = std::thread::Builder::new()
            .name("WAA-local-accept".to_string())
            .spawn(move || a2.local_accept_loop(local_listener))
        {
            handles.push(h);
        }

        *acc.threads.lock().unwrap_or_else(|e| e.into_inner()) = handles;
        Ok(acc)
    }

    pub fn listen_port(&self) -> u16 {
        self.listen_port.load(Ordering::SeqCst)
    }

    pub fn local_aa_port(&self) -> u16 {
        self.local_aa_port.load(Ordering::SeqCst)
    }

    pub fn is_phone_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    pub fn stop(&self) {
        if self.running.swap(false, Ordering::SeqCst) {
            self.connected.store(false, Ordering::SeqCst);
            if let Some((sock, _)) = self
                .pending_phone
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take()
            {
                let _ = sock.shutdown(Shutdown::Both);
            }
            let handles =
                std::mem::take(&mut *self.threads.lock().unwrap_or_else(|e| e.into_inner()));
            let cur = std::thread::current().id();
            for h in handles {
                if h.thread().id() != cur {
                    let _ = h.join();
                }
            }
            self.callbacks.log("WirelessAaAcceptor stopped");
        }
    }

    fn external_accept_loop(self: Arc<Self>, listener: TcpListener) {
        while self.running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((stream, addr)) => {
                    let peer = addr.to_string();
                    let _ = stream.set_nonblocking(false);
                    let _ = stream.set_nodelay(true);
                    self.callbacks
                        .log(&format!("Wireless AA phone connected via TCP from {peer}!"));
                    {
                        let mut slot = self.pending_phone.lock().unwrap_or_else(|e| e.into_inner());
                        if let Some((old, _)) = slot.replace((stream, peer.clone())) {
                            let _ = old.shutdown(Shutdown::Both);
                        }
                    }
                    self.connected.store(true, Ordering::SeqCst);
                    self.callbacks
                        .on_phone_connected(&peer, self.local_aa_port());
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(_) => {
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }

    fn local_accept_loop(self: Arc<Self>, listener: TcpListener) {
        while self.running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((local_stream, _)) => {
                    let _ = local_stream.set_nonblocking(false);
                    let _ = local_stream.set_nodelay(true);
                    let pending = self
                        .pending_phone
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .take();
                    let Some((phone_stream, peer)) = pending else {
                        let _ = local_stream.shutdown(Shutdown::Both);
                        continue;
                    };
                    let running = Arc::clone(&self.running);
                    let connected = Arc::clone(&self.connected);
                    let cbs = Arc::clone(&self.callbacks);
                    let _ = std::thread::Builder::new()
                        .name("WAA-splice".to_string())
                        .spawn(move || {
                            splice_streams(local_stream, phone_stream, &running);
                            connected.store(false, Ordering::SeqCst);
                            cbs.log(&format!("Wireless AA TCP splice ended for {peer}"));
                            cbs.on_phone_disconnected(&peer);
                        });
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(_) => {
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }
}

fn splice_streams(a: TcpStream, b: TcpStream, running: &Arc<AtomicBool>) {
    let Ok(mut a_read) = a.try_clone() else {
        return;
    };
    let Ok(mut b_write) = b.try_clone() else {
        return;
    };
    let mut b_read = b;
    let mut a_write = a;
    let _ = a_read.set_read_timeout(Some(Duration::from_millis(500)));
    let _ = b_read.set_read_timeout(Some(Duration::from_millis(500)));

    let run1 = Arc::clone(running);
    let t1 = std::thread::spawn(move || {
        let mut buf = [0u8; 32 * 1024];
        while run1.load(Ordering::SeqCst) {
            match a_read.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    if b_write.write_all(&buf[..n]).is_err() {
                        break;
                    }
                }
                Err(e)
                    if e.kind() == io::ErrorKind::WouldBlock
                        || e.kind() == io::ErrorKind::TimedOut =>
                {
                    continue;
                }
                Err(_) => break,
            }
        }
        let _ = b_write.shutdown(Shutdown::Both);
    });

    let mut buf = [0u8; 32 * 1024];
    while running.load(Ordering::SeqCst) {
        match b_read.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if a_write.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(e)
                if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(_) => break,
        }
    }
    let _ = a_write.shutdown(Shutdown::Both);
    let _ = t1.join();
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_profile() -> WirelessDongleProfile {
        WirelessDongleProfile {
            ip_address: "192.168.43.1".into(),
            port: WIRELESS_AA_TCP_PORT,
            ssid: "AndroidShare_AF99".into(),
            password: "autoforge-secret-pw".into(),
            bssid: "02:41:46:57:41:41".into(),
            security_mode: SECURITY_WPA2_PERSONAL,
            is_5ghz: false,
        }
    }

    #[test]
    fn rfcomm_bootstrap_sequence_matches_aaw_wire_spec() {
        let prof = test_profile();

        // 1. Version request frame encodes cleanly
        let ver_req = build_wifi_version_request(false);
        let (id, payload, used) = decode_rfcomm_frame(&ver_req).unwrap();
        assert_eq!(used, ver_req.len());
        assert_eq!(id, MSG_WIFI_VERSION_REQUEST);
        let fields = parse_fields(payload).unwrap();
        assert_eq!(fields.iter().find(|f| f.number == 1).unwrap().varint, 1);

        // 2. Phone replies WifiVersionResponse -> dongle emits WifiStartRequest(ip, 5288)
        let step1 = handle_phone_rfcomm_message(&prof, MSG_WIFI_VERSION_RESPONSE, &[]);
        assert_eq!(step1.replies.len(), 1);
        let (sid, spayload, _) = decode_rfcomm_frame(&step1.replies[0]).unwrap();
        assert_eq!(sid, MSG_WIFI_START_REQUEST);
        let sf = parse_fields(spayload).unwrap();
        assert_eq!(
            sf.iter()
                .find(|f| f.number == 1)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
            b"192.168.43.1"
        );
        assert_eq!(
            sf.iter().find(|f| f.number == 2).unwrap().varint,
            WIRELESS_AA_TCP_PORT as u64
        );

        // 3. Phone requests WifiInfoRequest -> dongle returns WifiInfoResponse(ssid, pass, bssid, WPA2, DYNAMIC)
        let step2 = handle_phone_rfcomm_message(&prof, MSG_WIFI_INFO_REQUEST, &[]);
        assert_eq!(step2.replies.len(), 1);
        let (iid, ipayload, _) = decode_rfcomm_frame(&step2.replies[0]).unwrap();
        assert_eq!(iid, MSG_WIFI_INFO_RESPONSE);
        let inf = parse_fields(ipayload).unwrap();
        assert_eq!(
            inf.iter()
                .find(|f| f.number == 1)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
            b"AndroidShare_AF99"
        );
        assert_eq!(
            inf.iter()
                .find(|f| f.number == 2)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
            b"autoforge-secret-pw"
        );
        assert_eq!(
            inf.iter().find(|f| f.number == 4).unwrap().varint,
            SECURITY_WPA2_PERSONAL as u64
        );
        assert_eq!(
            inf.iter().find(|f| f.number == 5).unwrap().varint,
            AP_TYPE_DYNAMIC as u64
        );

        // 4. Phone ping echoed verbatim as pong
        let ping_payload = ProtobufWriter::new().varint(1, 1_700_000_000_000).build();
        let step3 = handle_phone_rfcomm_message(&prof, MSG_WIFI_PING_REQUEST, &ping_payload);
        let (pid, ppayload, _) = decode_rfcomm_frame(&step3.replies[0]).unwrap();
        assert_eq!(pid, MSG_WIFI_PING_RESPONSE);
        assert_eq!(ppayload, ping_payload.as_slice());

        // 5. Phone reports WifiConnectionStatus(STATUS_SUCCESS)
        let st_payload = ProtobufWriter::new().int(1, STATUS_SUCCESS).build();
        let step4 = handle_phone_rfcomm_message(&prof, MSG_WIFI_CONNECTION_STATUS, &st_payload);
        assert_eq!(step4.connection_status, Some(STATUS_SUCCESS));
    }

    #[test]
    fn wireless_aa_acceptor_splices_phone_and_local_aa_session() {
        struct TestCb {
            connected: Arc<AtomicBool>,
        }
        impl WirelessAaAcceptorCallbacks for TestCb {
            fn log(&self, _line: &str) {}
            fn on_phone_connected(&self, _peer: &str, _local_aa_port: u16) {
                self.connected.store(true, Ordering::SeqCst);
            }
            fn on_phone_disconnected(&self, _peer: &str) {
                self.connected.store(false, Ordering::SeqCst);
            }
        }

        let flag = Arc::new(AtomicBool::new(false));
        let acc = WirelessAaAcceptor::start(
            0,
            Arc::new(TestCb {
                connected: Arc::clone(&flag),
            }),
        )
        .unwrap();

        let mut phone = TcpStream::connect(("127.0.0.1", acc.listen_port())).unwrap();
        for _ in 0..40 {
            if flag.load(Ordering::SeqCst) {
                break;
            }
            std::thread::sleep(Duration::from_millis(15));
        }
        assert!(acc.is_phone_connected());

        let mut hu = TcpStream::connect(("127.0.0.1", acc.local_aa_port())).unwrap();
        hu.write_all(b"AAP_VER_REQ").unwrap();
        let mut rbuf = [0u8; 11];
        phone.read_exact(&mut rbuf).unwrap();
        assert_eq!(&rbuf, b"AAP_VER_REQ");

        phone.write_all(b"AAP_VER_RSP").unwrap();
        hu.read_exact(&mut rbuf).unwrap();
        assert_eq!(&rbuf, b"AAP_VER_RSP");

        drop(phone);
        drop(hu);
        acc.stop();
    }
}
