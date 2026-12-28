//! Android Auto session (`AaSession`) JNI bridge and Java callback adapter.

use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use aa_proto::identity::AaIdentity;
use aa_proto::service_discovery::ServiceDiscoveryConfig;
use aa_proto::session::{AaSession, AaSessionCallbacks, AaSessionConfig, TouchPointer};
use bridge_core::diagnostics::hex_preview;
use jni::objects::{GlobalRef, JByteArray, JClass, JIntArray, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::{JNIEnv, JavaVM};
use log::error;
use serde::{Deserialize, Serialize};

use crate::jni_util::{
    attach_and_call, catch_or, jbytes_to_vec, jint_array_to_vec, jstr_to_string_or_empty,
    make_jstring_arg, to_jboolean,
};
use crate::policy_jni::ServiceDiscoveryConfigDto;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AaSessionConfigDto {
    #[serde(default = "default_host")]
    pub host: String,
    #[serde(default = "default_port")]
    pub port: u16,
    #[serde(default = "default_connect_timeout")]
    pub connect_timeout_ms: u64,
    #[serde(default = "default_read_timeout")]
    pub read_timeout_ms: u64,
    #[serde(default)]
    pub handshake_timeout_ms: u64,
    #[serde(default = "default_max_messages")]
    pub max_messages: usize,
    pub version_major: Option<u16>,
    pub version_minor: Option<u16>,
    #[serde(default = "default_max_attempts")]
    pub max_attempts: usize,
    #[serde(default = "default_retry_delay")]
    pub retry_delay_ms: u64,
    #[serde(default)]
    pub preview: bool,
    #[serde(default)]
    pub relay_pin: Option<String>,
}

fn default_host() -> String {
    "127.0.0.1".to_string()
}
fn default_port() -> u16 {
    5277
}
fn default_connect_timeout() -> u64 {
    5_000
}
fn default_read_timeout() -> u64 {
    15_000
}
fn default_max_messages() -> usize {
    2_000
}
fn default_max_attempts() -> usize {
    8
}
fn default_retry_delay() -> u64 {
    2_000
}

impl From<&AaSessionConfigDto> for AaSessionConfig {
    fn from(d: &AaSessionConfigDto) -> Self {
        Self {
            host: d.host.clone(),
            port: d.port,
            connect_timeout_ms: d.connect_timeout_ms,
            read_timeout_ms: d.read_timeout_ms,
            handshake_timeout_ms: d.handshake_timeout_ms,
            max_messages: d.max_messages,
            version_major: d.version_major,
            version_minor: d.version_minor,
            max_attempts: d.max_attempts,
            retry_delay_ms: d.retry_delay_ms,
            preview: d.preview,
            relay_pin: d.relay_pin.clone(),
        }
    }
}

static AA_NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static AA_SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<AaSession>>>> = OnceLock::new();

fn aa_registry() -> &'static Mutex<HashMap<i64, Arc<AaSession>>> {
    AA_SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub(crate) fn insert_aa_session(session: Arc<AaSession>) -> i64 {
    let handle = AA_NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
    aa_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .insert(handle, session);
    handle
}

pub(crate) fn get_aa_session(handle: i64) -> Option<Arc<AaSession>> {
    aa_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&handle)
        .cloned()
}

pub(crate) fn remove_aa_session(handle: i64) -> Option<Arc<AaSession>> {
    aa_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .remove(&handle)
}

struct JniAaCallbacks {
    vm: JavaVM,
    callback: Option<GlobalRef>,
}

impl Drop for JniAaCallbacks {
    fn drop(&mut self) {
        if let Some(gref) = self.callback.take() {
            let _guard = self.vm.attach_current_thread();
            drop(gref);
        }
    }
}

impl JniAaCallbacks {
    fn cb_ref(&self) -> Option<&GlobalRef> {
        self.callback.as_ref()
    }
}

impl AaSessionCallbacks for JniAaCallbacks {
    fn log(&self, line: &str) {
        let Some(cb) = self.cb_ref() else { return };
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

    fn log_bytes(&self, direction: &str, bytes: &[u8]) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let dir = make_jstring_arg(env, Some(direction))?;
            let arr = JObject::from(env.byte_array_from_slice(bytes)?);
            env.call_method(
                cb.as_obj(),
                "onLogBytes",
                "(Ljava/lang/String;[B)V",
                &[JValue::Object(&dir), JValue::Object(&arr)],
            )?;
            Ok(())
        });
    }

    fn verbose_logging(&self) -> bool {
        let Some(cb) = self.cb_ref() else {
            return false;
        };
        attach_and_call(&self.vm, false, |env| {
            let v = env
                .call_method(cb.as_obj(), "isVerboseLogging", "()Z", &[])?
                .z()?;
            Ok(v)
        })
    }

    fn hex_preview(&self, data: &[u8]) -> String {
        hex_preview(data, 64)
    }

    fn night_mode(&self) -> Option<bool> {
        let cb = self.cb_ref()?;
        attach_and_call(&self.vm, None, |env| {
            let v = env
                .call_method(cb.as_obj(), "getNightMode", "()I", &[])?
                .i()?;
            Ok(match v {
                0 => Some(false),
                1 => Some(true),
                _ => None,
            })
        })
    }

    fn bypass_driving_lock(&self) -> bool {
        let Some(cb) = self.cb_ref() else {
            return true;
        };
        attach_and_call(&self.vm, true, |env| {
            let v = env
                .call_method(cb.as_obj(), "isBypassDrivingLock", "()Z", &[])?
                .z()?;
            Ok(v)
        })
    }

    fn resolve_discovery_config(&self) -> ServiceDiscoveryConfig {
        let Some(cb) = self.cb_ref() else {
            return ServiceDiscoveryConfig::default();
        };
        attach_and_call(&self.vm, ServiceDiscoveryConfig::default(), |env| {
            let obj = env
                .call_method(
                    cb.as_obj(),
                    "resolveDiscoveryConfigJson",
                    "()Ljava/lang/String;",
                    &[],
                )?
                .l()?;
            let jstr = JString::from(obj);
            if jstr.is_null() {
                return Ok(ServiceDiscoveryConfig::default());
            }
            let raw = String::from(env.get_string(&jstr)?);
            let cfg = serde_json::from_str::<ServiceDiscoveryConfigDto>(&raw)
                .map(|dto| ServiceDiscoveryConfig::from(&dto))
                .unwrap_or_default();
            Ok(cfg)
        })
    }

    fn on_established(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onEstablished", "()V", &[])?;
            Ok(())
        });
    }

    fn on_gave_up(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onGaveUp", "()V", &[])?;
            Ok(())
        });
    }

    fn on_server_unresponsive(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onServerUnresponsive", "()V", &[])?;
            Ok(())
        });
    }

    fn on_video_frame(&self, timestamp_us: i64, nal: &[u8]) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let arr = JObject::from(env.byte_array_from_slice(nal)?);
            env.call_method(
                cb.as_obj(),
                "onVideoFrame",
                "(J[B)V",
                &[JValue::Long(timestamp_us), JValue::Object(&arr)],
            )?;
            Ok(())
        });
    }

    fn on_audio_codec_config(&self, csd0: &[u8]) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let arr = JObject::from(env.byte_array_from_slice(csd0)?);
            env.call_method(
                cb.as_obj(),
                "onAudioCodecConfig",
                "([B)V",
                &[JValue::Object(&arr)],
            )?;
            Ok(())
        });
    }

    fn on_audio_frame(&self, frame: &[u8]) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let arr = JObject::from(env.byte_array_from_slice(frame)?);
            env.call_method(
                cb.as_obj(),
                "onAudioFrame",
                "([B)V",
                &[JValue::Object(&arr)],
            )?;
            Ok(())
        });
    }

    fn on_audio_stop(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onAudioStop", "()V", &[])?;
            Ok(())
        });
    }

    fn on_mic_start(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onMicStart", "()V", &[])?;
            Ok(())
        });
    }

    fn on_mic_stop(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onMicStop", "()V", &[])?;
            Ok(())
        });
    }
}

pub(crate) fn is_loopback_host(host: &str) -> bool {
    let trimmed = host.trim();
    trimmed.eq_ignore_ascii_case("localhost")
        || trimmed
            .trim_matches(|c| c == '[' || c == ']')
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback())
}

pub(crate) fn is_allowed_aa_host(host: &str, has_relay_pin: bool) -> bool {
    if is_loopback_host(host) {
        return true;
    }
    if !has_relay_pin {
        return false;
    }
    let trimmed = host.trim();
    let Ok(std::net::IpAddr::V4(v4)) = trimmed.parse::<std::net::IpAddr>() else {
        return false;
    };
    v4.is_private() || v4.is_link_local()
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionCreate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    config_json: JString<'local>,
    cert_pem: JByteArray<'local>,
    key_pem: JByteArray<'local>,
    callback: JObject<'local>,
) -> jlong {
    catch_or(0, || {
        if callback.is_null() {
            error!("aaSessionCreate called with null callback");
            return 0;
        }
        let Ok(vm) = env.get_java_vm() else {
            error!("aaSessionCreate: failed to get JavaVM");
            return 0;
        };
        let Ok(global_cb) = env.new_global_ref(&callback) else {
            error!("aaSessionCreate: failed to create GlobalRef");
            return 0;
        };

        let raw_cfg = jstr_to_string_or_empty(&mut env, &config_json);
        let cfg = serde_json::from_str::<AaSessionConfigDto>(&raw_cfg)
            .map(|d| AaSessionConfig::from(&d))
            .unwrap_or_default();
        let has_pin = cfg
            .relay_pin
            .as_deref()
            .is_some_and(|p| !p.trim().is_empty());
        if !is_allowed_aa_host(&cfg.host, has_pin) {
            error!(
                "aaSessionCreate: refusing disallowed AA host '{}' (has_pin={has_pin})",
                cfg.host
            );
            return 0;
        }

        let cert = jbytes_to_vec(&mut env, &cert_pem);
        let key = jbytes_to_vec(&mut env, &key_pem);
        let identity = match AaIdentity::from_pem(&cert, &key, "") {
            Ok(id) => id,
            Err(e) => {
                error!("aaSessionCreate: AaIdentity::from_pem failed: {e}");
                return 0;
            }
        };

        let cb = Arc::new(JniAaCallbacks {
            vm,
            callback: Some(global_cb),
        });
        let session = AaSession::new(cfg, identity, cb);
        insert_aa_session(session)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionStart<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            session.start();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            session.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = remove_aa_session(handle) {
            session.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionPing<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            session.ping();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionSendTouch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    xs: JIntArray<'local>,
    ys: JIntArray<'local>,
    ids: JIntArray<'local>,
    action_index: jint,
    action: jint,
) {
    catch_or((), || {
        let Some(session) = get_aa_session(handle) else {
            return;
        };
        let xv = jint_array_to_vec(&mut env, &xs);
        let yv = jint_array_to_vec(&mut env, &ys);
        let idv = jint_array_to_vec(&mut env, &ids);
        let n = xv.len().min(yv.len()).min(idv.len());
        let pointers: Vec<TouchPointer> = (0..n)
            .map(|i| TouchPointer {
                x: xv[i],
                y: yv[i],
                pointer_id: idv[i],
            })
            .collect();
        session.send_touch(pointers, action_index, action);
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionSendKey<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    keycode: jint,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            session.send_key_tap(keycode);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionPushNightMode<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    is_night: jboolean,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            session.push_night_mode(is_night != 0);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionRequestKeyFrame<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            session.request_key_frame();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionSendMicPcm<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    pcm: JByteArray<'local>,
) {
    catch_or((), || {
        if let Some(session) = get_aa_session(handle) {
            let bytes = jbytes_to_vec(&mut env, &pcm);
            session.send_mic_pcm(&bytes);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionReplayCachedVideo<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        if let Some(session) = get_aa_session(handle) {
            session.replay_cached_video();
            to_jboolean(session.has_received_video())
        } else {
            0
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionIsConnectionActive<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(get_aa_session(handle).is_some_and(|s| s.is_connection_active()))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionHasReceivedVideo<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(get_aa_session(handle).is_some_and(|s| s.has_received_video()))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionLastVideoFrameAtMs<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlong {
    catch_or(0, || {
        get_aa_session(handle).map_or(0, |s| s.last_video_frame_at_ms())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaSessionLastMessageAtMs<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlong {
    catch_or(0, || {
        get_aa_session(handle).map_or(0, |s| s.last_message_at_ms())
    })
}
