//! Car session (`CarSession`) JNI bridge and Java callback adapter.

use std::collections::HashMap;
#[cfg(unix)]
use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use bridge_core::diagnostics::hex_preview;
use carlink_proto::car_session::{CarSession, CarSessionCallbacks, DeviceInfo};
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jlongArray};
use jni::{JNIEnv, JavaVM};
use log::error;
use serde::{Deserialize, Serialize};

use crate::jni_util::{
    attach_and_call, attach_daemon_and_call, catch_or, floats_to_jfloatarray, ints_to_jintarray,
    jbytes_to_vec, jstr_to_string_or_empty, longs_to_jlongarray, make_jstring_arg, to_jboolean,
};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceInfoDto {
    #[serde(default = "default_android")]
    pub brand: String,
    #[serde(default = "default_android")]
    pub model: String,
    #[serde(default = "default_os_version")]
    pub os_version: String,
    #[serde(default = "default_sdk_int")]
    pub sdk_int: i32,
    #[serde(default = "default_disp_w")]
    pub display_width_px: i32,
    #[serde(default = "default_disp_h")]
    pub display_height_px: i32,
}

fn default_android() -> String {
    "Android".to_string()
}
fn default_os_version() -> String {
    "14".to_string()
}
fn default_sdk_int() -> i32 {
    34
}
fn default_disp_w() -> i32 {
    1080
}
fn default_disp_h() -> i32 {
    2400
}

impl Default for DeviceInfoDto {
    fn default() -> Self {
        Self {
            brand: default_android(),
            model: default_android(),
            os_version: default_os_version(),
            sdk_int: default_sdk_int(),
            display_width_px: default_disp_w(),
            display_height_px: default_disp_h(),
        }
    }
}

impl From<&DeviceInfoDto> for DeviceInfo {
    fn from(d: &DeviceInfoDto) -> Self {
        Self {
            brand: d.brand.clone(),
            model: d.model.clone(),
            os_version: d.os_version.clone(),
            sdk_int: d.sdk_int,
            display_width_px: d.display_width_px,
            display_height_px: d.display_height_px,
        }
    }
}

static CAR_NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static CAR_SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<CarSession>>>> = OnceLock::new();

fn car_registry() -> &'static Mutex<HashMap<i64, Arc<CarSession>>> {
    CAR_SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub(crate) fn insert_car_session(session: Arc<CarSession>) -> i64 {
    let handle = CAR_NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
    car_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .insert(handle, session);
    handle
}

pub(crate) fn get_car_session(handle: i64) -> Option<Arc<CarSession>> {
    car_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&handle)
        .cloned()
}

pub(crate) fn remove_car_session(handle: i64) -> Option<Arc<CarSession>> {
    car_registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .remove(&handle)
}

#[cfg(unix)]
struct SharedFile(Arc<std::fs::File>);

#[cfg(unix)]
impl Read for SharedFile {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        (&*self.0).read(buf)
    }
}

#[cfg(unix)]
impl Write for SharedFile {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        (&*self.0).write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        (&*self.0).flush()
    }
}

struct JniCarCallbacks {
    vm: JavaVM,
    callback: Option<GlobalRef>,
}

impl Drop for JniCarCallbacks {
    fn drop(&mut self) {
        if let Some(gref) = self.callback.take() {
            let _guard = self.vm.attach_current_thread();
            drop(gref);
        }
    }
}

impl JniCarCallbacks {
    fn cb_ref(&self) -> Option<&GlobalRef> {
        self.callback.as_ref()
    }

    fn call_byte_array_getter(&self, name: &str) -> Vec<u8> {
        let Some(cb) = self.cb_ref() else {
            return Vec::new();
        };
        attach_and_call(&self.vm, Vec::new(), |env| {
            let obj = env.call_method(cb.as_obj(), name, "()[B", &[])?.l()?;
            let arr = JByteArray::from(obj);
            if arr.is_null() {
                return Ok(Vec::new());
            }
            env.convert_byte_array(&arr)
        })
    }
}

impl CarSessionCallbacks for JniCarCallbacks {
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

    fn log_bytes(&self, dir: &str, bytes: &[u8]) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let d = make_jstring_arg(env, Some(dir))?;
            let arr = JObject::from(env.byte_array_from_slice(bytes)?);
            env.call_method(
                cb.as_obj(),
                "onLogBytes",
                "(Ljava/lang/String;[B)V",
                &[JValue::Object(&d), JValue::Object(&arr)],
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

    fn video_bitrate_kbps(&self) -> i32 {
        let Some(cb) = self.cb_ref() else {
            return 0;
        };
        attach_and_call(&self.vm, 0, |env| {
            let v = env
                .call_method(cb.as_obj(), "getVideoBitrateKbps", "()I", &[])?
                .i()?;
            Ok(v)
        })
    }

    fn video_fps_preference(&self) -> i32 {
        let Some(cb) = self.cb_ref() else {
            return 0;
        };
        attach_and_call(&self.vm, 0, |env| {
            let v = env
                .call_method(cb.as_obj(), "getVideoFpsPreference", "()I", &[])?
                .i()?;
            Ok(v)
        })
    }

    fn adaptive_bitrate_enabled(&self) -> bool {
        let Some(cb) = self.cb_ref() else {
            return true;
        };
        attach_and_call(&self.vm, true, |env| {
            let v = env
                .call_method(cb.as_obj(), "isAdaptiveBitrateEnabled", "()Z", &[])?
                .z()?;
            Ok(v)
        })
    }

    fn query_gps_json(&self) -> Vec<u8> {
        self.call_byte_array_getter("queryGpsJson")
    }

    fn check_network_json(&self) -> Vec<u8> {
        self.call_byte_array_getter("checkNetworkJson")
    }

    fn on_client_info(
        &self,
        car_brand: Option<String>,
        car_model: Option<String>,
        car_id: Option<String>,
    ) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let b = make_jstring_arg(env, car_brand.as_deref())?;
            let m = make_jstring_arg(env, car_model.as_deref())?;
            let i = make_jstring_arg(env, car_id.as_deref())?;
            env.call_method(
                cb.as_obj(),
                "onClientInfo",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&b), JValue::Object(&m), JValue::Object(&i)],
            )?;
            Ok(())
        });
    }

    fn on_configure_encoder(&self, width: i32, height: i32, fps: i32, bit_rate: i32) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(
                cb.as_obj(),
                "onConfigureEncoder",
                "(IIII)V",
                &[
                    JValue::Int(width),
                    JValue::Int(height),
                    JValue::Int(fps),
                    JValue::Int(bit_rate),
                ],
            )?;
            Ok(())
        });
    }

    fn on_update_bitrate(&self, bit_rate_bps: i32) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(
                cb.as_obj(),
                "onUpdateBitrate",
                "(I)V",
                &[JValue::Int(bit_rate_bps)],
            )?;
            Ok(())
        });
    }

    fn on_request_key_frame(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onRequestKeyFrame", "()V", &[])?;
            Ok(())
        });
    }

    fn on_display_touch(&self, action: i32, x: f32, y: f32) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(
                cb.as_obj(),
                "onDisplayTouch",
                "(IFF)V",
                &[JValue::Int(action), JValue::Float(x), JValue::Float(y)],
            )?;
            Ok(())
        });
    }

    fn on_display_multi_touch(&self, ids: &[i32], actions: &[i32], xs: &[f32], ys: &[f32]) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let j_ids = JObject::from(unsafe {
                jni::objects::JIntArray::from_raw(ints_to_jintarray(env, ids))
            });
            let j_acts = JObject::from(unsafe {
                jni::objects::JIntArray::from_raw(ints_to_jintarray(env, actions))
            });
            let j_xs = JObject::from(unsafe {
                jni::objects::JFloatArray::from_raw(floats_to_jfloatarray(env, xs))
            });
            let j_ys = JObject::from(unsafe {
                jni::objects::JFloatArray::from_raw(floats_to_jfloatarray(env, ys))
            });
            if j_ids.is_null() || j_acts.is_null() || j_xs.is_null() || j_ys.is_null() {
                return Ok(());
            }
            env.call_method(
                cb.as_obj(),
                "onDisplayMultiTouch",
                "([I[I[F[F)V",
                &[
                    JValue::Object(&j_ids),
                    JValue::Object(&j_acts),
                    JValue::Object(&j_xs),
                    JValue::Object(&j_ys),
                ],
            )?;
            Ok(())
        });
    }

    fn on_display_redraw(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onDisplayRedraw", "()V", &[])?;
            Ok(())
        });
    }

    fn on_car_key(&self, android_keycode: i32) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(
                cb.as_obj(),
                "onCarKey",
                "(I)V",
                &[JValue::Int(android_keycode)],
            )?;
            Ok(())
        });
    }

    fn on_close_aa(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onCloseAa", "()V", &[])?;
            Ok(())
        });
    }

    fn on_streaming(&self) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(cb.as_obj(), "onStreaming", "()V", &[])?;
            Ok(())
        });
    }

    fn on_transport_closed(&self, reason: &str) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            let s = make_jstring_arg(env, Some(reason))?;
            env.call_method(
                cb.as_obj(),
                "onTransportClosed",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&s)],
            )?;
            Ok(())
        });
    }

    fn on_mirror_frame_stats(&self, size: usize) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(
                cb.as_obj(),
                "onMirrorFrameStats",
                "(I)V",
                &[JValue::Int(size as i32)],
            )?;
            Ok(())
        });
    }

    fn on_mirror_frame_dropped(&self, count: u64) {
        let Some(cb) = self.cb_ref() else { return };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(
                cb.as_obj(),
                "onMirrorFrameDropped",
                "(J)V",
                &[JValue::Long(count as i64)],
            )?;
            Ok(())
        });
    }
}

struct JniUsbIo {
    vm: JavaVM,
    bridge: Option<GlobalRef>,
}

impl Drop for JniUsbIo {
    fn drop(&mut self) {
        if let Some(gref) = self.bridge.take() {
            let _guard = self.vm.attach_current_thread();
            drop(gref);
        }
    }
}

impl JniUsbIo {
    fn call_close(&self) {
        let Some(b) = self.bridge.as_ref() else {
            return;
        };
        attach_and_call(&self.vm, (), |env| {
            env.call_method(b.as_obj(), "close", "()V", &[])?;
            Ok(())
        });
    }
}

struct JniUsbReader(Arc<JniUsbIo>);
impl std::io::Read for JniUsbReader {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let Some(b) = self.0.bridge.as_ref() else {
            return Ok(0);
        };
        let max_len = buf.len().min(64 * 1024) as i32;
        let result: Option<Vec<u8>> = attach_daemon_and_call(&self.0.vm, None, |env| {
            let obj = env
                .call_method(b.as_obj(), "read", "(I)[B", &[JValue::Int(max_len)])?
                .l()?;
            if obj.is_null() {
                return Ok(None);
            }
            let arr = JByteArray::from(obj);
            Ok(Some(env.convert_byte_array(&arr)?))
        });
        match result {
            Some(bytes) if bytes.is_empty() => Ok(0),
            Some(bytes) => {
                let n = bytes.len().min(buf.len());
                buf[..n].copy_from_slice(&bytes[..n]);
                Ok(n)
            }
            None => Err(std::io::Error::from_raw_os_error(5)),
        }
    }
}

struct JniUsbWriter(Arc<JniUsbIo>);
impl std::io::Write for JniUsbWriter {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        let Some(b) = self.0.bridge.as_ref() else {
            return Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "usb io closed",
            ));
        };
        let ok = attach_daemon_and_call(&self.0.vm, false, |env| {
            let arr = JObject::from(env.byte_array_from_slice(buf)?);
            let v = env
                .call_method(b.as_obj(), "write", "([B)Z", &[JValue::Object(&arr)])?
                .z()?;
            Ok(v)
        });
        if ok {
            Ok(buf.len())
        } else {
            Err(std::io::Error::from_raw_os_error(5))
        }
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionCreate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    device_json: JString<'local>,
    callback: JObject<'local>,
) -> jlong {
    catch_or(0, || {
        if callback.is_null() {
            error!("carSessionCreate called with null callback");
            return 0;
        }
        let Ok(vm) = env.get_java_vm() else {
            error!("carSessionCreate: failed to get JavaVM");
            return 0;
        };
        let Ok(global_cb) = env.new_global_ref(&callback) else {
            error!("carSessionCreate: failed to create GlobalRef");
            return 0;
        };

        let raw_dev = jstr_to_string_or_empty(&mut env, &device_json);
        let device = serde_json::from_str::<DeviceInfoDto>(&raw_dev)
            .map(|d| DeviceInfo::from(&d))
            .unwrap_or_default();

        let cb = Arc::new(JniCarCallbacks {
            vm,
            callback: Some(global_cb),
        });
        let session = CarSession::new(device, cb);
        insert_car_session(session)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionStartCableIo<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    is_qd: jboolean,
    usb_io: JObject<'local>,
) -> jboolean {
    catch_or(0, || {
        let Some(session) = get_car_session(handle) else {
            return 0;
        };
        if usb_io.is_null() {
            error!("carSessionStartCableIo called with null usb_io");
            return 0;
        }
        let Ok(vm) = env.get_java_vm() else {
            return 0;
        };
        let Ok(global_io) = env.new_global_ref(&usb_io) else {
            return 0;
        };
        let shared = Arc::new(JniUsbIo {
            vm,
            bridge: Some(global_io),
        });
        let reader = Box::new(JniUsbReader(Arc::clone(&shared)));
        let writer = Box::new(JniUsbWriter(Arc::clone(&shared)));
        let closer = Arc::clone(&shared);
        session.start_cable_with_close_hook(
            is_qd != 0,
            reader,
            writer,
            Box::new(move || closer.call_close()),
        );
        1
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionStartCable<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    is_qd: jboolean,
    fd: jint,
) -> jboolean {
    catch_or(0, || {
        let Some(session) = get_car_session(handle) else {
            return 0;
        };
        #[cfg(unix)]
        {
            use std::os::unix::io::FromRawFd;
            if fd < 0 {
                error!("carSessionStartCable called with invalid fd {fd}");
                return 0;
            }
            // Ownership of detached PFD `fd` transfers into Rust `Arc<File>`.
            let file = Arc::new(unsafe { std::fs::File::from_raw_fd(fd) });
            let reader: Box<dyn Read + Send> = Box::new(SharedFile(Arc::clone(&file)));
            let writer: Box<dyn Write + Send> = Box::new(SharedFile(file));
            session.start_cable(is_qd != 0, reader, writer);
            1
        }
        #[cfg(not(unix))]
        {
            let _ = (session, is_qd, fd);
            error!("carSessionStartCable is only supported on Unix/Android targets");
            0
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionStartWireless<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        let Some(session) = get_car_session(handle) else {
            return 0;
        };
        session.start_wireless();
        1
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionStartWirelessQd<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(0, || {
        let Some(session) = get_car_session(handle) else {
            return 0;
        };
        session.start_wireless_qd();
        1
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = get_car_session(handle) {
            session.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    catch_or((), || {
        if let Some(session) = remove_car_session(handle) {
            session.stop();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionMarkEncoderReady<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    ready: jboolean,
) {
    catch_or((), || {
        if let Some(session) = get_car_session(handle) {
            session.mark_encoder_ready(ready != 0);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionOnEncodedFrame<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
    is_config: jboolean,
    is_key: jboolean,
) {
    catch_or((), || {
        let Some(session) = get_car_session(handle) else {
            return;
        };
        let bytes = jbytes_to_vec(&mut env, &data);
        session.on_encoded_frame(&bytes, is_config != 0, is_key != 0);
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionIsReleased<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_or(1, || {
        to_jboolean(get_car_session(handle).is_none_or(|s| s.is_released()))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carSessionStatsSnapshot<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlongArray {
    catch_or(std::ptr::null_mut(), || {
        let vals = match get_car_session(handle) {
            Some(s) => {
                let (req, sent, enc, pull_q, pending) = s.stats_snapshot();
                [
                    req as i64,
                    sent as i64,
                    enc as i64,
                    pull_q as i64,
                    pending as i64,
                ]
            }
            None => [0, 0, 0, 0, 0],
        };
        longs_to_jlongarray(&mut env, &vals)
    })
}
