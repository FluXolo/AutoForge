//! Shared JNI conversion, panic-catching, exception-clearing, and DTO helpers.

use std::panic::{self, AssertUnwindSafe};
use std::ptr;

use jni::errors::Result as JniResult;
use jni::objects::{JByteArray, JIntArray, JObject, JString};
use jni::sys::{
    jboolean, jbyteArray, jfloatArray, jint, jintArray, jlongArray, jstring, JNI_FALSE, JNI_TRUE,
};
use jni::{AttachGuard, JNIEnv, JavaVM};
use log::error;

/// Wraps every JNI entry point so a Rust panic never unwinds across FFI.
pub fn catch_or<T>(default: T, f: impl FnOnce() -> T) -> T {
    match panic::catch_unwind(AssertUnwindSafe(f)) {
        Ok(val) => val,
        Err(_) => {
            error!("panic caught at aabridge JNI boundary");
            default
        }
    }
}

pub fn to_jboolean(b: bool) -> jboolean {
    if b {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

pub fn jstr_to_string(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Option<String> {
    if s.is_null() {
        return None;
    }
    match env.get_string(s) {
        Ok(java_str) => Some(String::from(java_str)),
        Err(e) => {
            error!("get_string failed: {e}");
            clear_pending_exception(env);
            None
        }
    }
}

pub fn jstr_to_string_or_empty(env: &mut JNIEnv<'_>, s: &JString<'_>) -> String {
    jstr_to_string(env, s).unwrap_or_default()
}

pub fn opt_string_to_jstr(env: &mut JNIEnv<'_>, opt: Option<&str>) -> jstring {
    match opt {
        Some(val) => match env.new_string(val) {
            Ok(js) => js.into_raw(),
            Err(e) => {
                error!("new_string failed: {e}");
                clear_pending_exception(env);
                ptr::null_mut()
            }
        },
        None => ptr::null_mut(),
    }
}

pub fn string_to_jstr(env: &mut JNIEnv<'_>, s: &str) -> jstring {
    opt_string_to_jstr(env, Some(s))
}

pub fn jbytes_to_vec(env: &mut JNIEnv<'_>, arr: &JByteArray<'_>) -> Vec<u8> {
    if arr.is_null() {
        return Vec::new();
    }
    match env.convert_byte_array(arr) {
        Ok(v) => v,
        Err(e) => {
            error!("convert_byte_array failed: {e}");
            clear_pending_exception(env);
            Vec::new()
        }
    }
}

pub fn bytes_to_jbytearray(env: &mut JNIEnv<'_>, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(arr) => arr.into_raw(),
        Err(e) => {
            error!("byte_array_from_slice failed: {e}");
            clear_pending_exception(env);
            ptr::null_mut()
        }
    }
}

pub fn jint_array_to_vec(env: &mut JNIEnv<'_>, arr: &JIntArray<'_>) -> Vec<i32> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = match env.get_array_length(arr) {
        Ok(n) if n > 0 => n as usize,
        Ok(_) => return Vec::new(),
        Err(e) => {
            error!("get_array_length failed: {e}");
            clear_pending_exception(env);
            return Vec::new();
        }
    };
    let mut out = vec![0 as jint; len];
    if let Err(e) = env.get_int_array_region(arr, 0, &mut out) {
        error!("get_int_array_region failed: {e}");
        clear_pending_exception(env);
        return Vec::new();
    }
    out
}

pub fn ints_to_jintarray(env: &mut JNIEnv<'_>, ints: &[i32]) -> jintArray {
    match env.new_int_array(ints.len() as i32) {
        Ok(arr) => {
            if let Err(e) = env.set_int_array_region(&arr, 0, ints) {
                error!("set_int_array_region failed: {e}");
                clear_pending_exception(env);
                return ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(e) => {
            error!("new_int_array failed: {e}");
            clear_pending_exception(env);
            ptr::null_mut()
        }
    }
}

pub fn floats_to_jfloatarray(env: &mut JNIEnv<'_>, floats: &[f32]) -> jfloatArray {
    match env.new_float_array(floats.len() as i32) {
        Ok(arr) => {
            if let Err(e) = env.set_float_array_region(&arr, 0, floats) {
                error!("set_float_array_region failed: {e}");
                clear_pending_exception(env);
                return ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(e) => {
            error!("new_float_array failed: {e}");
            clear_pending_exception(env);
            ptr::null_mut()
        }
    }
}

pub fn longs_to_jlongarray(env: &mut JNIEnv<'_>, longs: &[i64]) -> jlongArray {
    match env.new_long_array(longs.len() as i32) {
        Ok(arr) => {
            if let Err(e) = env.set_long_array_region(&arr, 0, longs) {
                error!("set_long_array_region failed: {e}");
                clear_pending_exception(env);
                return ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(e) => {
            error!("new_long_array failed: {e}");
            clear_pending_exception(env);
            ptr::null_mut()
        }
    }
}

pub fn clear_pending_exception(env: &mut JNIEnv<'_>) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

pub fn attach_and_call<R>(
    vm: &JavaVM,
    default: R,
    f: impl FnOnce(&mut JNIEnv<'_>) -> JniResult<R>,
) -> R {
    // Fast path: if this native thread is already attached (e.g., daemon worker),
    // reuse its JNIEnv directly (~5ns) instead of detaching/re-attaching in ART.
    if let Ok(mut env) = vm.get_env() {
        let res = env.with_local_frame(16, |env| match f(env) {
            Ok(val) => Ok(val),
            Err(e) => {
                clear_pending_exception(env);
                Err(e)
            }
        });
        return match res {
            Ok(val) => val,
            Err(e) => {
                error!("JNI callback invocation failed: {e}");
                default
            }
        };
    }
    let mut guard: AttachGuard<'_> = match vm.attach_current_thread() {
        Ok(g) => g,
        Err(e) => {
            error!("attach_current_thread failed: {e}");
            return default;
        }
    };
    let res = guard.with_local_frame(16, |env| match f(env) {
        Ok(val) => Ok(val),
        Err(e) => {
            clear_pending_exception(env);
            Err(e)
        }
    });
    match res {
        Ok(val) => val,
        Err(e) => {
            error!("JNI callback invocation failed: {e}");
            default
        }
    }
}

/// Attaches a long-lived Rust worker thread to the JVM as a **daemon** thread (with automatic
/// TLS-based detach on thread exit) on its first call, then reuses `vm.get_env()`
/// on all subsequent calls to eliminate per-frame ART thread creation/destruction
/// overhead during 60 fps USB I/O without ever blocking JVM shutdown.
pub fn attach_daemon_and_call<R>(
    vm: &JavaVM,
    default: R,
    f: impl FnOnce(&mut JNIEnv<'_>) -> JniResult<R>,
) -> R {
    let mut env = match vm.get_env() {
        Ok(e) => e,
        Err(_) => match vm.attach_current_thread_as_daemon() {
            Ok(e) => e,
            Err(e) => {
                error!("attach_current_thread_as_daemon failed: {e}");
                return default;
            }
        },
    };
    let res = env.with_local_frame(16, |env| match f(env) {
        Ok(val) => Ok(val),
        Err(e) => {
            clear_pending_exception(env);
            Err(e)
        }
    });
    match res {
        Ok(val) => val,
        Err(e) => {
            error!("JNI daemon callback failed: {e}");
            default
        }
    }
}

pub fn make_jstring_arg<'local>(
    env: &mut JNIEnv<'local>,
    opt: Option<&str>,
) -> JniResult<JObject<'local>> {
    match opt {
        Some(s) => Ok(JObject::from(env.new_string(s)?)),
        None => Ok(JObject::null()),
    }
}
