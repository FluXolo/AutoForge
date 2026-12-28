//! Diagnostics, rotating log file registry, and PerfStats JNI bindings.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::{Arc, Mutex, OnceLock};

use bridge_core::diagnostics::{hex_preview, DiagnosticLogger, PerfStats};
use bridge_core::drive_health::{
    evaluate_drive_health, format_shareable_report, DriveHealthReport, DriveHealthSampleInput,
};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;
use log::error;

use crate::jni_util::{
    catch_or, jbytes_to_vec, jstr_to_string_or_empty, opt_string_to_jstr, string_to_jstr,
};

static LOGGERS: OnceLock<Mutex<HashMap<String, Arc<DiagnosticLogger>>>> = OnceLock::new();
static PERF: OnceLock<PerfStats> = OnceLock::new();

pub(crate) fn perf_stats() -> &'static PerfStats {
    PERF.get_or_init(PerfStats::new)
}

pub(crate) fn get_or_create_logger(logs_dir: &str) -> Option<Arc<DiagnosticLogger>> {
    if logs_dir.is_empty() {
        return None;
    }
    let map = LOGGERS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut guard = map.lock().unwrap_or_else(|e| e.into_inner());
    Some(
        guard
            .entry(logs_dir.to_string())
            .or_insert_with(|| Arc::new(DiagnosticLogger::new(PathBuf::from(logs_dir))))
            .clone(),
    )
}

pub(crate) fn clear_all_for_dir(logs_dir: &str) {
    if let Some(logger) = get_or_create_logger(logs_dir) {
        logger.clear_all();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_initLogging<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    catch_or((), || {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("AABridgeNative"),
            );
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = log::max_level();
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_hexPreview<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
    max: jint,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let bytes = jbytes_to_vec(&mut env, &data);
        let out = hex_preview(&bytes, max.max(0) as usize);
        string_to_jstr(&mut env, &out)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_diagLog<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    logs_dir: JString<'local>,
    tag: JString<'local>,
    line: JString<'local>,
) {
    catch_or((), || {
        let dir = jstr_to_string_or_empty(&mut env, &logs_dir);
        let tag = jstr_to_string_or_empty(&mut env, &tag);
        let line = jstr_to_string_or_empty(&mut env, &line);
        if let Some(logger) = get_or_create_logger(&dir) {
            logger.log(&tag, &line);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_diagLogBytes<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    logs_dir: JString<'local>,
    tag: JString<'local>,
    dir_str: JString<'local>,
    data: JByteArray<'local>,
    len: jint,
) {
    catch_or((), || {
        let logs_dir = jstr_to_string_or_empty(&mut env, &logs_dir);
        let tag = jstr_to_string_or_empty(&mut env, &tag);
        let dir = jstr_to_string_or_empty(&mut env, &dir_str);
        let bytes = jbytes_to_vec(&mut env, &data);
        let n = len.max(0) as usize;
        if let Some(logger) = get_or_create_logger(&logs_dir) {
            logger.log_bytes(&tag, &dir, &bytes, n);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_diagLatestLogFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    logs_dir: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let dir = jstr_to_string_or_empty(&mut env, &logs_dir);
        let path = get_or_create_logger(&dir)
            .and_then(|l| l.latest_log_file())
            .map(|p| p.to_string_lossy().into_owned());
        opt_string_to_jstr(&mut env, path.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_diagZipAllLogs<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    logs_dir: JString<'local>,
    reports_dir: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let dir = jstr_to_string_or_empty(&mut env, &logs_dir);
        let reports = jstr_to_string_or_empty(&mut env, &reports_dir);
        if reports.is_empty() {
            return ptr::null_mut();
        }
        let path =
            get_or_create_logger(&dir).and_then(|l| match l.zip_all_logs(Path::new(&reports)) {
                Ok(p) => p.map(|pb| pb.to_string_lossy().into_owned()),
                Err(e) => {
                    error!("zip_all_logs failed: {e}");
                    None
                }
            });
        opt_string_to_jstr(&mut env, path.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_diagClearAll<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    logs_dir: JString<'local>,
) {
    catch_or((), || {
        let dir = jstr_to_string_or_empty(&mut env, &logs_dir);
        clear_all_for_dir(&dir);
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfRecordMirrorFrame<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    size: jint,
) {
    catch_or((), || {
        perf_stats().record_mirror_frame(size.max(0) as usize);
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfRecordAaFrame<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    size: jint,
) {
    catch_or((), || {
        perf_stats().record_aa_frame(size.max(0) as usize);
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfAddMirrorDropped<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    delta: jlong,
) {
    catch_or((), || {
        if delta > 0 {
            perf_stats().add_mirror_dropped(delta as u64);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfIncAaReconnects<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    catch_or((), || perf_stats().inc_aa_reconnects());
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfIncAaDecoderMisses<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    catch_or((), || perf_stats().inc_aa_decoder_misses());
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfSummary<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let summary = perf_stats().summary();
        string_to_jstr(&mut env, &summary)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_perfReset<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    catch_or((), || perf_stats().reset());
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_evaluateDriveHealthJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    input_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw = jstr_to_string_or_empty(&mut env, &input_json);
        let Ok(input) = serde_json::from_str::<DriveHealthSampleInput>(&raw) else {
            return ptr::null_mut();
        };
        let report = evaluate_drive_health(&input);
        let out = serde_json::to_string(&report).ok();
        opt_string_to_jstr(&mut env, out.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_formatDriveHealthShareText<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    report_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw = jstr_to_string_or_empty(&mut env, &report_json);
        let Ok(report) = serde_json::from_str::<DriveHealthReport>(&raw) else {
            return ptr::null_mut();
        };
        let text = format_shareable_report(&report);
        string_to_jstr(&mut env, &text)
    })
}
