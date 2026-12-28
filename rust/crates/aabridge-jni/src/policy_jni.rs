//! Stateless policy, geometry, discovery, settings, support, update, nearby, and CarHello JNI bindings.

use std::collections::BTreeMap;
use std::net::IpAddr;
use std::ptr;

use aa_proto::night_mode::{evaluate_auto_brightness, is_night, solar_altitude_deg};
use aa_proto::service_discovery::{
    AaResolution, AaServiceDiscovery, ResolveConfigInput, ServiceDiscoveryConfig,
};
use bridge_core::app_state::{
    home_state, is_repeated_attach, should_auto_connect, should_auto_open_aa_server,
};
use bridge_core::connection_state::{CarLink, ConnectionPhase, ConnectionSnapshot, WirelessPhase};
use bridge_core::display_math::{compute_aa_display_layout, map_aa_touch};
use bridge_core::head_unit_ui::inspect_head_unit_ui;
use bridge_core::link_policy::{
    after_failed_attempt, carbit_reconnect_delay_ms, is_transport_io_failure,
    qd_absent_accessory_should_stop, qd_reconnect_delay_ms, should_stop_on_error,
};
use bridge_core::obd2::{
    compute_boost_kpa, is_clear_dtc_ack, parse_atrv_volts, parse_dtc_response,
    parse_mode01_response,
};
use bridge_core::settings::{video_dpi_auto, CarProfiles};
use bridge_core::update::{is_allowed_apk_url, is_update_available, parse_latest_release_json};
use carlink_proto::car_session::{
    aa_stalled, is_listening, lost_server, may_auto_open_aa, CarScreen, CarScreenInfo,
};
use carlink_proto::nearby::{find_car, is_car_type, list_order, NearbyDevice, RememberedCar};
use carlink_proto::socket_transport::{accepts_interface, total_accepted};
use carlink_proto::CarHello;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jdouble, jfloat, jint, jintArray, jlong, jstring};
use jni::JNIEnv;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::jni_util::{
    catch_or, ints_to_jintarray, jstr_to_string, jstr_to_string_or_empty, opt_string_to_jstr,
    string_to_jstr, to_jboolean,
};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseInfoDto {
    pub tag_name: String,
    pub version: String,
    pub title: String,
    pub release_url: String,
    pub apk_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResolveConfigInputDto {
    #[serde(default)]
    pub preview: bool,
    pub custom_width: Option<i32>,
    pub custom_height: Option<i32>,
    pub car_orientation_portrait: Option<bool>,
    pub car_screen_is_portrait: Option<bool>,
    pub car_width: i32,
    pub car_height: i32,
    #[serde(default)]
    pub downscale_720p: bool,
    #[serde(default = "default_frame_rate_hz")]
    pub frame_rate_hz: i32,
    #[serde(default = "default_true")]
    pub dpi_auto: bool,
    #[serde(default = "default_dpi_manual")]
    pub dpi_manual: i32,
    #[serde(default)]
    pub auto_crop: bool,
    #[serde(default = "default_true")]
    pub fill_mode_is_fit: bool,
    #[serde(default)]
    pub phone_media_audio: bool,
    #[serde(default)]
    pub prefer_pcm_audio: bool,
    #[serde(default = "default_display_w")]
    pub display_width_px: i32,
    #[serde(default = "default_display_h")]
    pub display_height_px: i32,
    #[serde(default = "default_display_dpi")]
    pub display_density_dpi: i32,
}

fn default_frame_rate_hz() -> i32 {
    60
}
fn default_true() -> bool {
    true
}
fn default_dpi_manual() -> i32 {
    160
}
fn default_display_w() -> i32 {
    1080
}
fn default_display_h() -> i32 {
    2400
}
fn default_display_dpi() -> i32 {
    420
}

impl From<&ResolveConfigInputDto> for ResolveConfigInput {
    fn from(d: &ResolveConfigInputDto) -> Self {
        let custom_wh = match (d.custom_width, d.custom_height) {
            (Some(w), Some(h)) if w > 0 && h > 0 => Some((w, h)),
            _ => None,
        };
        Self {
            preview: d.preview,
            custom_wh,
            car_orientation_portrait: d.car_orientation_portrait,
            car_screen_is_portrait: d.car_screen_is_portrait,
            car_width: d.car_width,
            car_height: d.car_height,
            downscale_720p: d.downscale_720p,
            frame_rate_hz: d.frame_rate_hz,
            dpi_auto: d.dpi_auto,
            dpi_manual: d.dpi_manual,
            auto_crop: d.auto_crop,
            fill_mode_is_fit: d.fill_mode_is_fit,
            phone_media_audio: d.phone_media_audio,
            prefer_pcm_audio: d.prefer_pcm_audio,
            display_width_px: d.display_width_px,
            display_height_px: d.display_height_px,
            display_density_dpi: d.display_density_dpi,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceDiscoveryConfigDto {
    pub resolution_protocol_value: i32,
    pub video_width: i32,
    pub video_height: i32,
    pub frame_rate: i32,
    pub density: i32,
    pub touch_width: i32,
    pub touch_height: i32,
    pub width_margin: i32,
    pub height_margin: i32,
    #[serde(default = "default_display_name")]
    pub display_name: String,
    #[serde(default)]
    pub driver_position: i32,
    #[serde(default)]
    pub phone_media_audio: bool,
    #[serde(default)]
    pub prefer_pcm_audio: bool,
    #[serde(default)]
    pub description: String,
}

fn default_display_name() -> String {
    "AutoForge".to_string()
}

pub(crate) fn resolution_from_protocol_value(val: i32) -> AaResolution {
    AaResolution::ALL
        .into_iter()
        .find(|r| r.protocol_value() == val)
        .unwrap_or(AaResolution::R1920X1080)
}

impl From<&ServiceDiscoveryConfig> for ServiceDiscoveryConfigDto {
    fn from(c: &ServiceDiscoveryConfig) -> Self {
        Self {
            resolution_protocol_value: c.resolution.protocol_value(),
            video_width: c.resolution.width(),
            video_height: c.resolution.height(),
            frame_rate: c.frame_rate,
            density: c.density,
            touch_width: c.touch_width,
            touch_height: c.touch_height,
            width_margin: c.width_margin,
            height_margin: c.height_margin,
            display_name: c.display_name.clone(),
            driver_position: c.driver_position,
            phone_media_audio: c.phone_media_audio,
            prefer_pcm_audio: c.prefer_pcm_audio,
            description: AaServiceDiscovery::describe(c),
        }
    }
}

impl From<&ServiceDiscoveryConfigDto> for ServiceDiscoveryConfig {
    fn from(d: &ServiceDiscoveryConfigDto) -> Self {
        Self {
            resolution: resolution_from_protocol_value(d.resolution_protocol_value),
            frame_rate: d.frame_rate,
            density: d.density,
            touch_width: d.touch_width,
            touch_height: d.touch_height,
            width_margin: d.width_margin,
            height_margin: d.height_margin,
            display_name: d.display_name.clone(),
            driver_position: d.driver_position,
            phone_media_audio: d.phone_media_audio,
            prefer_pcm_audio: d.prefer_pcm_audio,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AaDisplayLayoutDto {
    pub width: i32,
    pub height: i32,
}

pub(crate) fn resolve_discovery_json_helper(input_json: &str) -> String {
    let cfg = match serde_json::from_str::<ResolveConfigInputDto>(input_json) {
        Ok(dto) => AaServiceDiscovery::resolve_config(&ResolveConfigInput::from(&dto)),
        Err(_) => ServiceDiscoveryConfig::default(),
    };
    let dto = ServiceDiscoveryConfigDto::from(&cfg);
    serde_json::to_string(&dto).unwrap_or_else(|_| "{}".to_string())
}

pub(crate) fn parse_release_dto(body: &str, current_version: &str) -> Option<String> {
    let info = parse_latest_release_json(body, current_version)
        .ok()
        .flatten()?;
    let dto = ReleaseInfoDto {
        tag_name: info.tag_name,
        version: info.version,
        title: info.title,
        release_url: info.html_url,
        apk_url: info.apk_url,
    };
    serde_json::to_string(&dto).ok()
}

fn snapshot_from_ordinals(phase: i32, car_link: i32, wireless_phase: i32) -> ConnectionSnapshot {
    ConnectionSnapshot {
        phase: ConnectionPhase::from_i32(phase).unwrap_or(ConnectionPhase::Disconnected),
        link: CarLink::from_i32(car_link).unwrap_or(CarLink::None),
        wireless: WirelessPhase::from_i32(wireless_phase).unwrap_or(WirelessPhase::Idle),
        ..Default::default()
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_homeState<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    server_running: jboolean,
    car_connected: jboolean,
    wireless_phase_ordinal: jint,
) -> jint {
    catch_or(0, || {
        let wp = WirelessPhase::from_i32(wireless_phase_ordinal).unwrap_or(WirelessPhase::Idle);
        home_state(server_running != 0, car_connected != 0, wp) as jint
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_shouldAutoConnect<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    phase_ordinal: jint,
    car_link_ordinal: jint,
    wireless_phase_ordinal: jint,
    has_remembered_car: jboolean,
) -> jboolean {
    catch_or(0, || {
        let snap = snapshot_from_ordinals(phase_ordinal, car_link_ordinal, wireless_phase_ordinal);
        to_jboolean(should_auto_connect(&snap, has_remembered_car != 0))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isRepeatedAttach<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    redelivered: jboolean,
    phase_ordinal: jint,
    car_link_ordinal: jint,
) -> jboolean {
    catch_or(0, || {
        let snap = snapshot_from_ordinals(phase_ordinal, car_link_ordinal, 0);
        to_jboolean(is_repeated_attach(redelivered != 0, &snap))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_shouldAutoOpenAaServer<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    car_screen_ordinal: jint,
    server_running: jboolean,
) -> jboolean {
    catch_or(0, || {
        let screen = CarScreen::from_i32(car_screen_ordinal).unwrap_or(CarScreen::Closed);
        to_jboolean(should_auto_open_aa_server(screen, server_running != 0))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_shouldStopOnError<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    previous_phase_ordinal: jint,
    phase_ordinal: jint,
    car_link_ordinal: jint,
    wireless_phase_ordinal: jint,
) -> jboolean {
    catch_or(0, || {
        let prev = ConnectionPhase::from_i32(previous_phase_ordinal)
            .unwrap_or(ConnectionPhase::Disconnected);
        let snap = snapshot_from_ordinals(phase_ordinal, car_link_ordinal, wireless_phase_ordinal);
        to_jboolean(should_stop_on_error(prev, &snap))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_afterFailedAttempt<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    reconnect_until: jlong,
    now_ms: jlong,
) -> jint {
    catch_or(-1, || match after_failed_attempt(reconnect_until, now_ms) {
        Some(phase) => phase as jint,
        None => -1,
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isTransportIoFailure<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    reason: JString<'local>,
) -> jboolean {
    catch_or(0, || {
        let r = jstr_to_string_or_empty(&mut env, &reason);
        to_jboolean(is_transport_io_failure(&r))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_qdReconnectDelayMs<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    attempt: jint,
) -> jlong {
    catch_or(6_000, || qd_reconnect_delay_ms(attempt.max(0) as usize))
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_qdAbsentAccessoryShouldStop<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    consecutive_absent: jint,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(qd_absent_accessory_should_stop(consecutive_absent))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carbitReconnectDelayMs<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    attempt: jint,
) -> jlong {
    catch_or(-1, || carbit_reconnect_delay_ms(attempt).unwrap_or(-1))
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_videoDpiAuto<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    width: jint,
    height: jint,
) -> jint {
    catch_or(160, || video_dpi_auto(width, height))
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isNightMode<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    lat: jdouble,
    lon: jdouble,
    epoch_millis: jlong,
) -> jboolean {
    catch_or(0, || to_jboolean(is_night(lat, lon, epoch_millis)))
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_solarAltitudeDeg<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    lat: jdouble,
    lon: jdouble,
    epoch_millis: jlong,
) -> jdouble {
    catch_or(0.0, || solar_altitude_deg(lat, lon, epoch_millis))
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_evaluateAutoBrightnessJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    has_lat_lon: jboolean,
    lat: jdouble,
    lon: jdouble,
    epoch_millis: jlong,
    local_hour: jint,
    has_lux: jboolean,
    ambient_lux: jfloat,
    lux_threshold: jfloat,
    car_night_state: jint,
    previous_night: jboolean,
    curve_enabled: jboolean,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let (opt_lat, opt_lon) = if has_lat_lon != 0 {
            (Some(lat), Some(lon))
        } else {
            (None, None)
        };
        let opt_lux = if has_lux != 0 {
            Some(ambient_lux)
        } else {
            None
        };
        let car_night = match car_night_state {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        };
        let decision = evaluate_auto_brightness(
            opt_lat,
            opt_lon,
            epoch_millis,
            local_hour,
            opt_lux,
            lux_threshold,
            car_night,
            previous_night != 0,
            curve_enabled != 0,
        );
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct BrightnessDto {
            is_night: bool,
            dim_alpha: f32,
            solar_altitude_deg: f64,
            source: String,
        }
        let dto = BrightnessDto {
            is_night: decision.is_night,
            dim_alpha: decision.dim_alpha,
            solar_altitude_deg: decision.solar_altitude_deg,
            source: decision.source,
        };
        let json = serde_json::to_string(&dto).unwrap_or_else(|_| "{}".to_string());
        string_to_jstr(&mut env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_obdParseMode01Json<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    pid_cmd: JString<'local>,
    raw: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let cmd = jstr_to_string_or_empty(&mut env, &pid_cmd);
        let resp = jstr_to_string_or_empty(&mut env, &raw);
        let json = parse_mode01_response(&cmd, &resp).and_then(|r| serde_json::to_string(&r).ok());
        opt_string_to_jstr(&mut env, json.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_obdParseAtrvVolts<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw: JString<'local>,
) -> jdouble {
    catch_or(-1.0, || {
        let resp = jstr_to_string_or_empty(&mut env, &raw);
        parse_atrv_volts(&resp).unwrap_or(-1.0)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_obdParseDtcsJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw: JString<'local>,
    pending: jboolean,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let resp = jstr_to_string_or_empty(&mut env, &raw);
        let list = parse_dtc_response(&resp, pending != 0);
        let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_string());
        string_to_jstr(&mut env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_obdIsClearAck<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw: JString<'local>,
) -> jboolean {
    catch_or(0, || {
        let resp = jstr_to_string_or_empty(&mut env, &raw);
        to_jboolean(is_clear_dtc_ack(&resp))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_obdComputeBoostKpa<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    map_kpa: jdouble,
    baro_kpa: jdouble,
) -> jdouble {
    catch_or(0.0, || {
        let baro = if baro_kpa > 0.0 { Some(baro_kpa) } else { None };
        compute_boost_kpa(map_kpa, baro)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_inspectHeadUnitUiJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    xml: JString<'local>,
    guess_by_position: jboolean,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw_xml = jstr_to_string_or_empty(&mut env, &xml);
        let decision = inspect_head_unit_ui(&raw_xml, guess_by_position != 0);
        let json = serde_json::to_string(&decision).unwrap_or_else(|_| "{}".to_string());
        string_to_jstr(&mut env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isAllowedUpdateUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> jboolean {
    catch_or(0, || {
        let s = jstr_to_string_or_empty(&mut env, &url);
        to_jboolean(is_allowed_apk_url(&s))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isUpdateAvailable<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    latest_version: JString<'local>,
    current_version: JString<'local>,
) -> jboolean {
    catch_or(0, || {
        let latest = jstr_to_string_or_empty(&mut env, &latest_version);
        let current = jstr_to_string_or_empty(&mut env, &current_version);
        to_jboolean(is_update_available(&latest, &current))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_parseLatestReleaseJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    json: JString<'local>,
    current_version: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let body = jstr_to_string_or_empty(&mut env, &json);
        let current = jstr_to_string_or_empty(&mut env, &current_version);
        let out = parse_release_dto(&body, &current);
        opt_string_to_jstr(&mut env, out.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_computeAaDisplayLayout<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    area_w: jint,
    area_h: jint,
    video_w: jint,
    video_h: jint,
    width_margin: jint,
    height_margin: jint,
    fill_mode: jboolean,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let layout = compute_aa_display_layout(
            area_w,
            area_h,
            video_w,
            video_h,
            width_margin,
            height_margin,
            fill_mode != 0,
        );
        let dto = AaDisplayLayoutDto {
            width: layout.width,
            height: layout.height,
        };
        let json = serde_json::to_string(&dto).unwrap_or_else(|_| "{}".to_string());
        string_to_jstr(&mut env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_mapAaTouch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_x: jfloat,
    raw_y: jfloat,
    view_w: jint,
    view_h: jint,
    video_w: jint,
    video_h: jint,
    width_margin: jint,
    height_margin: jint,
) -> jintArray {
    catch_or(ptr::null_mut(), || {
        let pt = map_aa_touch(
            raw_x,
            raw_y,
            view_w,
            view_h,
            video_w,
            video_h,
            width_margin,
            height_margin,
        );
        ints_to_jintarray(&mut env, &[pt.x, pt.y])
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_resolveAaDiscoveryConfigJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    input_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let input = jstr_to_string_or_empty(&mut env, &input_json);
        let json = resolve_discovery_json_helper(&input);
        string_to_jstr(&mut env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_describeAaDiscoveryConfigJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    config_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw = jstr_to_string_or_empty(&mut env, &config_json);
        let cfg = serde_json::from_str::<ServiceDiscoveryConfigDto>(&raw)
            .map(|d| ServiceDiscoveryConfig::from(&d))
            .unwrap_or_default();
        string_to_jstr(&mut env, &AaServiceDiscovery::describe(&cfg))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carHelloSend<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    local_ip: JString<'local>,
    package_name: JString<'local>,
    port: jint,
) -> jboolean {
    catch_or(0, || {
        let host = jstr_to_string_or_empty(&mut env, &host);
        let local = jstr_to_string(&mut env, &local_ip).and_then(|s| s.parse::<IpAddr>().ok());
        let pkg = jstr_to_string(&mut env, &package_name)
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| CarHello::CARBITLINK_PACKAGE.to_string());
        let port = if port > 0 && port <= 65535 {
            port as u16
        } else {
            CarHello::PORT
        };
        to_jboolean(CarHello::send(&host, local, &pkg, port))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_findCarJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    peers_json: JString<'local>,
    remembered_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let peers_raw = jstr_to_string_or_empty(&mut env, &peers_json);
        let rem_raw = jstr_to_string_or_empty(&mut env, &remembered_json);
        let peers: Vec<NearbyDevice> = serde_json::from_str(&peers_raw).unwrap_or_default();
        let Ok(rem) = serde_json::from_str::<RememberedCar>(&rem_raw) else {
            return ptr::null_mut();
        };
        let matched = find_car(&peers, &rem);
        let out = serde_json::to_string(&matched).unwrap_or_else(|_| r#"{"kind":"None"}"#.into());
        string_to_jstr(&mut env, &out)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isCarType<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    primary_type: JString<'local>,
) -> jboolean {
    catch_or(0, || {
        let s = jstr_to_string(&mut env, &primary_type);
        to_jboolean(is_car_type(s.as_deref()))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_listOrderJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    peers_json: JString<'local>,
    remembered_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let peers_raw = jstr_to_string_or_empty(&mut env, &peers_json);
        let rem_raw = jstr_to_string(&mut env, &remembered_json);
        let peers: Vec<NearbyDevice> = serde_json::from_str(&peers_raw).unwrap_or_default();
        let rem: Option<RememberedCar> =
            rem_raw.and_then(|r| serde_json::from_str::<RememberedCar>(&r).ok());
        let ordered = list_order(&peers, rem.as_ref());
        let out = serde_json::to_string(&ordered).unwrap_or_else(|_| "[]".into());
        string_to_jstr(&mut env, &out)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_acceptsInterface<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    name: JString<'local>,
) -> jboolean {
    catch_or(0, || {
        let iface = jstr_to_string(&mut env, &name);
        to_jboolean(accepts_interface(iface.as_deref()))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_isPortListening<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    port: jint,
) -> jboolean {
    catch_or(0, || {
        if (1..=65535).contains(&port) {
            to_jboolean(is_listening(port as u16))
        } else {
            0
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_mayAutoOpenAa<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    released: jboolean,
    car_screen_ordinal: jint,
) -> jboolean {
    catch_or(0, || {
        let screen = CarScreen::from_i32(car_screen_ordinal).unwrap_or(CarScreen::Closed);
        to_jboolean(may_auto_open_aa(released != 0, screen))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_aaStalled<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    silent_ms: jlong,
    video_stale_ms: jlong,
    silent_limit_ms: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(aa_stalled(silent_ms, video_stale_ms, silent_limit_ms))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_lostServer<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    connection_active: jboolean,
    inactive_for_ms: jlong,
) -> jboolean {
    catch_or(0, || {
        to_jboolean(lost_server(connection_active != 0, inactive_for_ms))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carScreenUpdate<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    width: jint,
    height: jint,
) {
    catch_or((), || CarScreenInfo::update(width, height));
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carScreenWidth<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_or(0, CarScreenInfo::width)
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carScreenHeight<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_or(0, CarScreenInfo::height)
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carScreenFps<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_or(0, CarScreenInfo::fps)
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carScreenIsPortrait<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_or(-1, || match CarScreenInfo::is_portrait() {
        Some(true) => 1,
        Some(false) => 0,
        None => -1,
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carProfilesSnapshotFromJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    map_json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw = jstr_to_string_or_empty(&mut env, &map_json);
        let parsed: BTreeMap<String, Value> = serde_json::from_str(&raw).unwrap_or_default();
        let snap = CarProfiles::snapshot_from_map(&parsed);
        opt_string_to_jstr(&mut env, snap.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_carProfilesParseSnapshot<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    json: JString<'local>,
) -> jstring {
    catch_or(ptr::null_mut(), || {
        let raw = jstr_to_string_or_empty(&mut env, &json);
        let out =
            CarProfiles::parse_snapshot(&raw).and_then(|map| serde_json::to_string(&map).ok());
        opt_string_to_jstr(&mut env, out.as_deref())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_caraalink_nativebridge_NativeBridge_socketTransportAccepted<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_or(0, total_accepted)
}
