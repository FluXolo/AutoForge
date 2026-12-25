//! Wi-Fi Direct TCP transport (`SocketTransport.kt`) and `CarTransport` trait.

use std::collections::VecDeque;
use std::io::{Read, Write};
use std::net::{IpAddr, Shutdown, SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Instant;

use crate::mirror::{BytesLogger, MirrorStream, StreamHandler, StreamRouter};

pub trait CarTransport: Send + Sync {
    fn stop(&self, reason: &str);
}

/// The car only reaches us over Wi-Fi Direct; anyone on the phone's other networks is refused.
pub fn accepts_interface(name: Option<&str>) -> bool {
    name.is_some_and(|n| n.starts_with("p2p"))
}

static TOTAL_ACCEPTED: AtomicI32 = AtomicI32::new(0);

/// Total number of accepted Wi-Fi Direct TCP connections across all `SocketTransport` instances.
pub fn total_accepted() -> i32 {
    TOTAL_ACCEPTED.load(Ordering::SeqCst)
}

struct QueuedWrite {
    bytes: Vec<u8>,
    at: Instant,
}

struct SocketQueue {
    items: VecDeque<QueuedWrite>,
}

pub struct SocketStream {
    local_id: i32,
    closed: AtomicBool,
    queue: Mutex<SocketQueue>,
    cv: Condvar,
    socket: Mutex<Option<TcpStream>>,
}

impl SocketStream {
    fn new(local_id: i32, socket: TcpStream, log: Arc<dyn Fn(&str) + Send + Sync>) -> Arc<Self> {
        let writer_sock = socket.try_clone().ok();
        let s = Arc::new(Self {
            local_id,
            closed: AtomicBool::new(false),
            queue: Mutex::new(SocketQueue {
                items: VecDeque::new(),
            }),
            cv: Condvar::new(),
            socket: Mutex::new(Some(socket)),
        });
        let s_clone = Arc::clone(&s);
        let _ = std::thread::Builder::new()
            .name(format!("SocketTransport-write-{local_id}"))
            .spawn(move || {
                let Some(mut out) = writer_sock else {
                    s_clone.close();
                    return;
                };
                loop {
                    let item = {
                        let mut q = s_clone.queue.lock().unwrap_or_else(|e| e.into_inner());
                        while q.items.is_empty() && !s_clone.closed.load(Ordering::SeqCst) {
                            let (guard, _) = s_clone
                                .cv
                                .wait_timeout(q, std::time::Duration::from_millis(250))
                                .unwrap_or_else(|e| e.into_inner());
                            q = guard;
                        }
                        if s_clone.closed.load(Ordering::SeqCst) {
                            break;
                        }
                        q.items.pop_front()
                    };
                    let Some(item) = item else {
                        continue;
                    };
                    if let Err(e) = out.write_all(&item.bytes).and_then(|_| out.flush()) {
                        log(&format!("write failed on stream {local_id}: {e}"));
                        s_clone.close();
                        break;
                    }
                }
            });
        s
    }

    pub fn close(&self) {
        if self.closed.swap(true, Ordering::SeqCst) {
            return;
        }
        {
            let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
            q.items.clear();
        }
        self.cv.notify_all();
        if let Some(s) = self.socket.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = s.shutdown(Shutdown::Both);
        }
    }
}

impl MirrorStream for SocketStream {
    fn local_id(&self) -> i32 {
        self.local_id
    }

    fn is_closed(&self) -> bool {
        self.closed.load(Ordering::SeqCst)
    }

    fn write(&self, data: &[u8]) {
        if self.closed.load(Ordering::SeqCst) || data.is_empty() {
            return;
        }
        let item = QueuedWrite {
            bytes: data.to_vec(),
            at: Instant::now(),
        };
        {
            let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
            q.items.push_back(item);
        }
        self.cv.notify_one();
    }

    fn backlog_age_ms(&self) -> i64 {
        let q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
        q.items
            .front()
            .map_or(0, |item| item.at.elapsed().as_millis() as i64)
    }

    fn clear_backlog(&self) {
        let mut q = self.queue.lock().unwrap_or_else(|e| e.into_inner());
        q.items.clear();
    }
}

pub struct SocketTransport {
    running: AtomicBool,
    listening: AtomicBool,
    accepted: AtomicI32,
    next_id: AtomicI32,
    dispatch: Mutex<()>,
    streams: Mutex<Vec<Arc<SocketStream>>>,
    listeners: Mutex<Vec<(u16, TcpListener)>>,
    log: Arc<dyn Fn(&str) + Send + Sync>,
    log_bytes: BytesLogger,
    handler_for: StreamRouter,
    on_closed: Box<dyn Fn(&str) + Send + Sync>,
    iface_for_addr: Box<dyn Fn(IpAddr) -> Option<String> + Send + Sync>,
}

impl SocketTransport {
    pub const PXC_PORT: u16 = 10922;
    pub const PORTS: [u16; 3] = [10922, 10921, 10920];

    pub fn new(
        log: Arc<dyn Fn(&str) + Send + Sync>,
        log_bytes: BytesLogger,
        handler_for: StreamRouter,
        on_closed: Box<dyn Fn(&str) + Send + Sync>,
    ) -> Arc<Self> {
        Arc::new(Self {
            running: AtomicBool::new(false),
            listening: AtomicBool::new(false),
            accepted: AtomicI32::new(0),
            next_id: AtomicI32::new(1),
            dispatch: Mutex::new(()),
            streams: Mutex::new(Vec::new()),
            listeners: Mutex::new(Vec::new()),
            log,
            log_bytes,
            handler_for,
            on_closed,
            iface_for_addr: Box::new(default_interface_for_addr),
        })
    }

    pub fn accepted_count(&self) -> i32 {
        self.accepted.load(Ordering::SeqCst)
    }

    pub fn is_listening(&self) -> bool {
        self.listening.load(Ordering::SeqCst)
    }

    pub fn lookup_stream(&self, local_id: i32) -> Option<Arc<dyn MirrorStream>> {
        self.streams
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .iter()
            .find(|s| s.local_id == local_id)
            .map(|s| Arc::clone(s) as Arc<dyn MirrorStream>)
    }

    pub fn start(self: &Arc<Self>) {
        if self
            .running
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return;
        }
        let mut bound_ports = Vec::new();
        for port in Self::PORTS {
            match TcpListener::bind(SocketAddr::from(([0, 0, 0, 0], port))) {
                Ok(listener) => {
                    let _ = listener.set_nonblocking(true);
                    if let Ok(cloned) = listener.try_clone() {
                        self.listeners
                            .lock()
                            .unwrap_or_else(|e| e.into_inner())
                            .push((port, cloned));
                    }
                    bound_ports.push(port.to_string());
                    let me = Arc::clone(self);
                    let _ = std::thread::Builder::new()
                        .name(format!("SocketTransport-accept-{port}"))
                        .spawn(move || me.accept_loop(listener, port));
                }
                Err(e) => {
                    (self.log)(&format!("listen on {port} failed: {e}"));
                }
            }
        }
        self.listening
            .store(!bound_ports.is_empty(), Ordering::SeqCst);
        (self.log)(&format!("listening on {}", bound_ports.join(", ")));
    }

    fn accept_loop(self: &Arc<Self>, listener: TcpListener, port: u16) {
        while self.running.load(Ordering::SeqCst) {
            match listener.accept() {
                Ok((socket, peer)) => {
                    let iface = socket
                        .local_addr()
                        .ok()
                        .and_then(|a| (self.iface_for_addr)(a.ip()));
                    if !accepts_interface(iface.as_deref()) {
                        (self.log)(&format!("refused tcp:{port} from {peer} on {iface:?}"));
                        let _ = socket.shutdown(Shutdown::Both);
                        continue;
                    }
                    let _ = socket.set_nonblocking(false);
                    let _ = socket.set_nodelay(true);
                    let service = format!("tcp:{port}");
                    let handler = (self.handler_for)(&service);
                    (self.log)(&format!("car connected to tcp:{port} from {peer}"));
                    self.accepted.fetch_add(1, Ordering::SeqCst);
                    TOTAL_ACCEPTED.fetch_add(1, Ordering::SeqCst);
                    let Some(handler) = handler else {
                        let _ = socket.shutdown(Shutdown::Both);
                        continue;
                    };
                    let id = self.next_id.fetch_add(1, Ordering::SeqCst);
                    let Ok(reader_sock) = socket.try_clone() else {
                        continue;
                    };
                    let stream = SocketStream::new(id, socket, Arc::clone(&self.log));
                    self.streams
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .push(Arc::clone(&stream));
                    let me = Arc::clone(self);
                    let _ = std::thread::Builder::new()
                        .name(format!("SocketTransport-read-{port}"))
                        .spawn(move || me.read_loop(stream, reader_sock, handler, port));
                }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(std::time::Duration::from_millis(25));
                }
                Err(_) => break,
            }
        }
    }

    fn read_loop(
        self: &Arc<Self>,
        stream: Arc<SocketStream>,
        mut reader: TcpStream,
        handler: Arc<dyn StreamHandler>,
        port: u16,
    ) {
        {
            let _g = self.dispatch.lock().unwrap_or_else(|e| e.into_inner());
            handler.on_open(&*stream);
        }
        let mut buf = [0u8; 64 * 1024];
        let mut reads = 0usize;
        let mut reason = format!("car closed tcp:{port}");
        loop {
            match reader.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    if reads < 2 {
                        (self.log_bytes)(&format!("RX tcp:{port}"), &buf[..n]);
                        reads += 1;
                    }
                    let _g = self.dispatch.lock().unwrap_or_else(|e| e.into_inner());
                    handler.on_data(&*stream, &buf[..n]);
                }
                Err(e) => {
                    reason = format!("read failed on tcp:{port}: {e}");
                    break;
                }
            }
        }
        (self.log)(&reason);
        stream.close();
        self.streams
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .retain(|s| s.local_id != stream.local_id);
        {
            let _g = self.dispatch.lock().unwrap_or_else(|e| e.into_inner());
            handler.on_close(&*stream);
        }
        if port == Self::PXC_PORT {
            self.stop(&reason);
        }
    }
}

impl CarTransport for SocketTransport {
    fn stop(&self, reason: &str) {
        if !self.running.swap(false, Ordering::SeqCst) {
            return;
        }
        self.listening.store(false, Ordering::SeqCst);
        (self.log)(&format!("stopping: {reason}"));
        self.listeners
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        let all: Vec<_> = self
            .streams
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .drain(..)
            .collect();
        for s in all {
            s.close();
        }
        (self.on_closed)(reason);
    }
}

#[cfg(unix)]
fn default_interface_for_addr(ip: IpAddr) -> Option<String> {
    use std::ffi::CStr;
    use std::net::{Ipv4Addr, Ipv6Addr};

    unsafe {
        let mut ifaddrs: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut ifaddrs) != 0 || ifaddrs.is_null() {
            return None;
        }
        let mut cur = ifaddrs;
        let mut found = None;
        while !cur.is_null() {
            let ifa = &*cur;
            if !ifa.ifa_addr.is_null() && !ifa.ifa_name.is_null() {
                let sa_family = (*ifa.ifa_addr).sa_family as i32;
                let matched = match (ip, sa_family) {
                    (IpAddr::V4(v4), libc::AF_INET) => {
                        let sin = &*(ifa.ifa_addr as *const libc::sockaddr_in);
                        let addr = Ipv4Addr::from(u32::from_be(sin.sin_addr.s_addr));
                        addr == v4
                    }
                    (IpAddr::V6(v6), libc::AF_INET6) => {
                        let sin6 = &*(ifa.ifa_addr as *const libc::sockaddr_in6);
                        let addr = Ipv6Addr::from(sin6.sin6_addr.s6_addr);
                        addr == v6
                    }
                    _ => false,
                };
                if matched {
                    found = CStr::from_ptr(ifa.ifa_name)
                        .to_str()
                        .ok()
                        .map(str::to_string);
                    break;
                }
            }
            cur = ifa.ifa_next;
        }
        libc::freeifaddrs(ifaddrs);
        found
    }
}

#[cfg(not(unix))]
fn default_interface_for_addr(_ip: IpAddr) -> Option<String> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn accepts_only_the_wifi_direct_interface() {
        assert!(accepts_interface(Some("p2p-wlan0-0")));
        assert!(!accepts_interface(Some("wlan0")));
        assert!(!accepts_interface(Some("lo")));
        assert!(!accepts_interface(None));
    }

    #[test]
    fn socket_stream_clear_backlog_flushes_queued_frames() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let client = TcpStream::connect(addr).unwrap();
        let s = Arc::new(SocketStream {
            local_id: 1,
            closed: AtomicBool::new(false),
            queue: Mutex::new(SocketQueue {
                items: VecDeque::new(),
            }),
            cv: Condvar::new(),
            socket: Mutex::new(Some(client)),
        });
        s.write(b"stale-frame-1");
        s.write(b"stale-frame-2");
        std::thread::sleep(Duration::from_millis(20));
        assert!(s.backlog_age_ms() >= 15);
        s.clear_backlog();
        assert_eq!(0, s.backlog_age_ms());
        assert!(s.queue.lock().unwrap().items.is_empty());
        s.close();
    }
}
