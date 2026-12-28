//! JNI bridge for Spare-Phone Wireless Relay host & discovery (`aa_proto::relay`).

use std::collections::HashMap;
use std::ptr;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use aa_proto::relay::{
    discover_relay_host, pin_digest_hex, RelayHost, RelayHostCallbacks, ReverseBridgeCallbacks,
    ReverseRelayBridge, RELAY_TCP_PORT, RELAY_UDP_PORT, REVERSE_RELAY_PORT,
};
use aa_proto::wireless_rfcomm::{
    build_wifi_start_request, build_wifi_version_request, handle_phone_rfcomm_message,
    WirelessAaAcceptor, WirelessAaAcceptorCallbacks, WirelessDongleProfile, SECURITY_WPA2_PERSONAL,
    WIRELESS_AA_TCP_PORT,
};
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::{JNIEnv, JavaVM};
use log::error;
use serde::{Deserialize, Serialize};

use crate::jni_util::{
    attach_and_call, bytes_to_jbytearray, catch_or, jbytes_to_vec, jstr_to_string,
    jstr_to_string_or_empty, make_jstring_arg, opt_string_to_jstr, string_to_jstr, to_jboolean,
};

static RELAY_NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static RELAY_HOSTS: OnceLock<Mutex<HashMap<i64, Arc<RelayHost>>>> = OnceLock::new();
static REVERSE_BRIDGES: OnceLock<Mutex<HashMap<i64, Arc<ReverseRelayBridge>>>> = OnceLock::new();
static WAA_ACCEPTORS: OnceLock<Mutex<HashMap<i64, Arc<WirelessAaAcceptor>>>> = OnceLock::new();
static ACTIVE_REVERSE_CLIENT: OnceLock<Mutex<Option<Arc<std::sync::atomic::AtomicBool>>>> =
    OnceLock::new();

fn waa_acceptor_registry() -> &'static Mutex<HashMap<i64, Arc<WirelessAaAcceptor>>> {
    WAA_ACCEPTORS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn active_reverse_client_slot() -> &'static Mutex<Option<Arc<std::sync::atomic::AtomicBool>>> {
    ACTIVE_REVERSE_CLIENT.get_or_init(|| Mutex::new(None))
}

fn relay_registry() -> &'static Mutex<HashMap<i64, Arc<RelayHost>>> {
    RELAY_HOSTS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn reverse_registry() -> &'static Mutex<HashMap<i64, Arc<ReverseRelayBridge>>> {
    REVERSE_BRIDGES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn insert_relay_host(host: Arc<RelayHost>) -> i64 {
    let handle = RELAY_NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
    relay_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .insert(handle, host);
    handle
}

fn get_relay_host(handle: i64) -> Option<Arc<RelayHost>> {
    relay_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&handle)
        .cloned()
}

fn remove_relay_host(handle: i64) -> Option<Arc<RelayHost>> {
    relay_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .remove(&handle)
}

struct JniRelayCallbacks {
    vm: JavaVM,
    callback: Option<GlobalRef>,
}

impl Drop for JniRelayCallbacks {
    fn drop(&mut self) {
        if let Some(gref) = self.callback.take() {
            let _guard = self.vm.attach_current_thread();
            drop(gref);
        }
    }
}

impl RelayHostCallbacks for JniRelayCallbacks {
    fn log(&self, line: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(line))?;
            env.call_method(
                cb.as_obj(),
                "onLog",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn is_aa_server_running(&self) -> bool {
        let Some(cb) = self.callback.as_ref() else {
            return false;
        };
        attach_and_call(&self.vm, false, |env| {
            let v = env
                .call_method(cb.as_obj(), "isAaServerRunning", "()Z", &[])?
                .z()?;
            Ok(v)
        })
    }

    fn on_needs_aa_server(&self) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onNeedsAaServer", "()V", &[])?;
            Ok(())
        });
    }

    fn on_client_connected(&self, peer: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onClientConnected",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn on_client_disconnected(&self, peer: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onClientDisconnected",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn on_bad_pin(&self, peer: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onBadPin",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }
}

struct JniReverseBridgeCallbacks {
    vm: JavaVM,
    callback: Option<GlobalRef>,
}

impl Drop for JniReverseBridgeCallbacks {
    fn drop(&mut self) {
        if let Some(gref) = self.callback.take() {
            let _guard = self.vm.attach_current_thread();
            drop(gref);
        }
    }
}

impl ReverseBridgeCallbacks for JniReverseBridgeCallbacks {
    fn log(&self, line: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(line))?;
            env.call_method(
                cb.as_obj(),
                "onLog",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn on_main_phone_connected(&self, peer: &str, local_aa_port: u16) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onMainPhoneConnected",
                "(Ljava/lang/String;I)V",
                &[JValue::Object(&s), JValue::Int(local_aa_port as i32)],
            )?;
            Ok(())
        });
    }

    fn on_main_phone_disconnected(&self, peer: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onMainPhoneDisconnected",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn on_bad_pin(&self, peer: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onBadPin",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct RelayHostInfoDto {
    ip: String,
    port: u16,
    aa_ready: bool,
    name: String,
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayHostStart<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    pin: JString<'local>,
    device_name: JString<'local>,
    callback: JObject<'local>,
) -> jlong {
    catch_or(0, || {
        if callback.is_null() {
            error!("relayHostStart called with null callback");
            return 0;
        }
        let Ok(vm) = env.get_java_vm() else {
            return 0;
        };
        let Ok(global_cb) = env.new_global_ref(&callback) else {
            return 0;
        };
        let pin_str = jstr_to_string_or_empty(&mut env, &pin);
        let name_str = jstr_to_string_or_empty(&mut env, &device_name);
        if pin_str.trim().is_empty() {
            error!("relayHostStart: empty PIN");
            return 0;
        }
        let cb = Arc::new(JniRelayCallbacks {
            vm,
            callback: Some(global_cb),
        });
        match RelayHost::start(&pin_str, name_str, RELAY_TCP_PORT, RELAY_UDP_PORT, 5277, cb) {
            Ok(host) => insert_relay_host(host),
            Err(e) => {
                error!("relayHostStart failed: {e}");
                0
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayHostStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(host) = get_relay_host(handle) {
            host.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayHostDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(host) = remove_relay_host(handle) {
            host.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayHostIsClientConnected<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(get_relay_host(handle).is_some_and(|h| h.is_client_connected()))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayDiscoverHostJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    gateway_hint: JString<'local>,
    saved_ip: JString<'local>,
    timeout_ms: jlong,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let gw = jstr_to_string(&mut env, &gateway_hint);
        let saved = jstr_to_string(&mut env, &saved_ip);
        let info = discover_relay_host(
            gw.as_deref(),
            saved.as_deref(),
            RELAY_UDP_PORT,
            timeout_ms.max(200) as u64,
        );
        let json = info.and_then(|i| {
            let dto = RelayHostInfoDto {
                ip: i.ip,
                port: i.port,
                aa_ready: i.aa_ready,
                name: i.name,
            };
            serde_json::to_string(&dto).ok()
        });
        opt_string_to_jstr(&mut env, json.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayPinDigestHex<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    pin: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let pin_str = jstr_to_string_or_empty(&mut env, &pin);
        let hex = pin_digest_hex(&pin_str);
        string_to_jstr(&mut env, &hex)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayReverseBridgeStart<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    pin: JString<'local>,
    callback: JObject<'local>,
) -> jlong {
    catch_or(0, || {
        if callback.is_null() {
            error!("relayReverseBridgeStart called with null callback");
            return 0;
        }
        let Ok(vm) = env.get_java_vm() else {
            return 0;
        };
        let Ok(global_cb) = env.new_global_ref(&callback) else {
            return 0;
        };
        let pin_str = jstr_to_string_or_empty(&mut env, &pin);
        if pin_str.trim().is_empty() {
            error!("relayReverseBridgeStart: empty PIN");
            return 0;
        }
        let cb = Arc::new(JniReverseBridgeCallbacks {
            vm,
            callback: Some(global_cb),
        });
        match ReverseRelayBridge::start(&pin_str, REVERSE_RELAY_PORT, cb) {
            Ok(bridge) => {
                let handle = RELAY_NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
                reverse_registry()
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .insert(handle, bridge);
                handle
            }
            Err(e) => {
                error!("relayReverseBridgeStart failed: {e}");
                0
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayReverseBridgeLocalPort<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    catch_or(0, || {
        reverse_registry()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&handle)
            .map_or(0, |b| b.local_aa_port() as jint)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayReverseBridgeIsConnected<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(
            reverse_registry()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(&handle)
                .is_some_and(|b| b.is_connected()),
        )
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayReverseBridgeDestroy<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(bridge) = reverse_registry()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&handle)
        {
            bridge.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayReverseClientStop<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    catch_or((), || {
        if let Some(flag) = active_reverse_client_slot()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            flag.store(false, Ordering::SeqCst);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_relayReverseClientRunFd<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    fd: jint,
    pin: JString<'local>,
    aa_port: jint,
) -> jint {
    catch_or(3, || {
        let pin_str = jstr_to_string_or_empty(&mut env, &pin);
        #[cfg(unix)]
        {
            use aa_proto::relay::{run_reverse_client, RelayError};
            use std::os::unix::io::FromRawFd;
            if fd < 0 || aa_port <= 0 || aa_port > u16::MAX as i32 {
                return 3;
            }
            let stream = unsafe { std::net::TcpStream::from_raw_fd(fd) };
            let running = Arc::new(std::sync::atomic::AtomicBool::new(true));
            {
                let mut slot = active_reverse_client_slot()
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                if let Some(prev) = slot.replace(Arc::clone(&running)) {
                    prev.store(false, Ordering::SeqCst);
                }
            }
            match run_reverse_client(stream, &pin_str, aa_port as u16, running, |line| {
                log::info!("{line}");
            }) {
                Ok(()) => 0,
                Err(RelayError::BadPin) => 1,
                Err(RelayError::NoAaServer) => 2,
                Err(_) => 3,
            }
        }
        #[cfg(not(unix))]
        {
            let _ = (fd, pin_str, aa_port);
            3
        }
    })
}

// =========================================================================
// STANDARD WIRELESS ANDROID AUTO RFCOMM RESPONDER + TCP ACCEPTOR (Spare Phone)
// =========================================================================

struct JniWaaAcceptorCallbacks {
    vm: JavaVM,
    callback: Option<GlobalRef>,
}

impl Drop for JniWaaAcceptorCallbacks {
    fn drop(&mut self) {
        if let Some(gref) = self.callback.take() {
            let _guard = self.vm.attach_current_thread();
            drop(gref);
        }
    }
}

impl WirelessAaAcceptorCallbacks for JniWaaAcceptorCallbacks {
    fn log(&self, line: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(line))?;
            env.call_method(
                cb.as_obj(),
                "onLog",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn on_phone_connected(&self, peer: &str, local_aa_port: u16) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onPhoneConnected",
                "(Ljava/lang/String;I)V",
                &[JValue::Object(&s), JValue::Int(local_aa_port as i32)],
            )?;
            Ok(())
        });
    }

    fn on_phone_disconnected(&self, peer: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(peer))?;
            env.call_method(
                cb.as_obj(),
                "onPhoneDisconnected",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WaaProfileDto {
    ip_address: String,
    #[serde(default = "default_waa_port")]
    port: u16,
    ssid: String,
    password: String,
    #[serde(default)]
    bssid: String,
    #[serde(default = "default_wpa2")]
    security_mode: i32,
    #[serde(default)]
    is_5ghz: bool,
}

fn default_waa_port() -> u16 {
    WIRELESS_AA_TCP_PORT
}

fn default_wpa2() -> i32 {
    SECURITY_WPA2_PERSONAL
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct WaaStepDto {
    replies_hex: Vec<String>,
    event: String,
    connection_status: Option<i32>,
}

fn to_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaBuildVersionRequest<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    is_5ghz: jboolean,
) -> jbyteArray {
    catch_or(ptr::null_mut(), || {
        let bytes = build_wifi_version_request(is_5ghz != 0);
        bytes_to_jbytearray(&mut env, &bytes)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaBuildStartRequest<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    ip: JString<'local>,
    port: jint,
) -> jbyteArray {
    catch_or(ptr::null_mut(), || {
        let ip_str = jstr_to_string_or_empty(&mut env, &ip);
        let p = if (1..=65535).contains(&port) {
            port as u16
        } else {
            WIRELESS_AA_TCP_PORT
        };
        let bytes = build_wifi_start_request(&ip_str, p);
        bytes_to_jbytearray(&mut env, &bytes)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaHandlePhoneFrameJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_json: JString<'local>,
    msg_id: jint,
    payload: JByteArray<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw = jstr_to_string_or_empty(&mut env, &profile_json);
        let Ok(dto) = serde_json::from_str::<WaaProfileDto>(&raw) else {
            return ptr::null_mut();
        };
        let prof = WirelessDongleProfile {
            ip_address: dto.ip_address,
            port: dto.port,
            ssid: dto.ssid,
            password: dto.password,
            bssid: dto.bssid,
            security_mode: dto.security_mode,
            is_5ghz: dto.is_5ghz,
        };
        let bytes = jbytes_to_vec(&mut env, &payload);
        let step =
            handle_phone_rfcomm_message(&prof, msg_id.clamp(0, u16::MAX as i32) as u16, &bytes);
        let out = WaaStepDto {
            replies_hex: step.replies.iter().map(|r| to_hex(r)).collect(),
            event: step.event,
            connection_status: step.connection_status,
        };
        let json = serde_json::to_string(&out).unwrap_or_else(|_| "{}".to_string());
        string_to_jstr(&mut env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaAcceptorStart<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    listen_port: jint,
    callback: JObject<'local>,
) -> jlong {
    catch_or(0, || {
        if callback.is_null() {
            return 0;
        }
        let Ok(vm) = env.get_java_vm() else {
            return 0;
        };
        let Ok(global_cb) = env.new_global_ref(&callback) else {
            return 0;
        };
        let port = if (0..=65535).contains(&listen_port) {
            listen_port as u16
        } else {
            WIRELESS_AA_TCP_PORT
        };
        let cb = Arc::new(JniWaaAcceptorCallbacks {
            vm,
            callback: Some(global_cb),
        });
        match WirelessAaAcceptor::start(port, cb) {
            Ok(acc) => {
                let handle = RELAY_NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
                waa_acceptor_registry()
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .insert(handle, acc);
                handle
            }
            Err(e) => {
                error!("waaAcceptorStart failed on port {port}: {e}");
                0
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaAcceptorListenPort<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    catch_or(0, || {
        waa_acceptor_registry()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&handle)
            .map_or(0, |a| a.listen_port() as jint)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaAcceptorLocalPort<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    catch_or(0, || {
        waa_acceptor_registry()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&handle)
            .map_or(0, |a| a.local_aa_port() as jint)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaAcceptorIsConnected<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(
            waa_acceptor_registry()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(&handle)
                .is_some_and(|a| a.is_phone_connected()),
        )
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_waaAcceptorDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(acc) = waa_acceptor_registry()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&handle)
        {
            acc.stop();
        }
    });
}
