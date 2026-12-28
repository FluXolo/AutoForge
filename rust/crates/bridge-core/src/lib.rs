//! Core application state, link policies, settings/profiles, support rules, diagnostics, and updates.

pub mod app_state;
pub mod connection_state;
pub mod diagnostics;
pub mod display_math;
pub mod drive_health;
pub mod head_unit_ui;
pub mod link_policy;
pub mod obd2;
pub mod settings;
pub mod update;

pub use app_state::{
    car_to_retry, home_state, is_repeated_attach, should_auto_connect, should_auto_open_aa_server,
    HomeState, SetupProgress,
};
pub use connection_state::{
    CarLink, ConnectionPhase, ConnectionSnapshot, ConnectionStateHolder, WirelessPhase,
};
pub use diagnostics::{hex_preview, DiagnosticLogger, FrameRateCounter, PerfStats};
pub use display_math::{
    compute_aa_display_layout, map_aa_touch, AaDisplayLayout, MappedTouchPoint,
};
pub use drive_health::{
    evaluate_drive_health, format_duration, format_shareable_report, thermal_headroom_label,
    DriveHealthReport, DriveHealthSampleInput,
};
pub use head_unit_ui::{inspect_head_unit_ui, HeadUnitUiDecision, AA_PACKAGE};
pub use link_policy::{
    after_failed_attempt, carbit_reconnect_delay_ms, is_transport_io_failure,
    qd_absent_accessory_should_stop, qd_reconnect_delay_ms, should_stop_on_error,
    MAX_CARBIT_RECONNECT_ATTEMPTS, MAX_QD_ABSENT_ACCESSORY_ATTEMPTS,
};
pub use obd2::{
    compute_boost_kpa, decode_j2012_code, describe_dtc, is_clear_dtc_ack, kpa_to_psi,
    parse_atrv_volts, parse_dtc_response, parse_mode01_response, ObdDtcEntry, ObdPidReading,
    ELM327_INIT_COMMANDS, FAST_PIDS, SLOW_PIDS,
};
pub use settings::{
    video_dpi_auto, AaAudioRoute, AaFillMode, CarOrientation, CarProfiles, ResolutionMode,
    UsbRoleOverride, PROFILE_KEYS,
};
pub use update::{is_update_available, parse_latest_release_json, ReleaseInfo, DEFAULT_REPO};
