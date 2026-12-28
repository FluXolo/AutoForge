//! Settings enums, auto-DPI calculation, and `CarProfiles` JSON snapshots (`AppSettings.kt`, `CarProfiles.kt`).

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ResolutionMode {
    Auto,
    Custom,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum UsbRoleOverride {
    Auto,
    ForceAccessory,
    ForceHost,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum AaAudioRoute {
    BtPreferred,
    DeviceOnly,
    PhoneDirect,
    LosslessPcm,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CarOrientation {
    Auto,
    Landscape,
    Portrait,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum AaFillMode {
    Fit,
    Fill,
}

pub const PROFILE_KEYS: [&str; 19] = [
    "car_orientation",
    "video_resolution_mode",
    "video_resolution_custom_width",
    "video_resolution_custom_height",
    "video_frame_rate",
    "video_bitrate_kbps",
    "video_dpi_auto",
    "video_dpi_manual",
    "aa_fill_mode",
    "aa_audio_route",
    "projection_mode",
    "shizuku_audio_router",
    "night_mode_pref",
    "auto_brightness_curve",
    "ambient_lux_threshold",
    "adaptive_bitrate",
    "h264_high_profile",
    "video_downscale_720p",
    "aa_auto_crop",
];

pub fn video_dpi_auto(width: i32, height: i32) -> i32 {
    let short_side = width.min(height) as f32;
    ((short_side / 720.0) * 213.0).clamp(120.0, 320.0) as i32
}

pub struct CarProfiles;

impl CarProfiles {
    pub fn snapshot_from_map(all: &BTreeMap<String, Value>) -> Option<String> {
        let mut obj = Map::new();
        for key in PROFILE_KEYS {
            if let Some(val) = all.get(key) {
                match val {
                    Value::Bool(b) => {
                        obj.insert(key.to_string(), Value::Bool(*b));
                    }
                    Value::String(s) => {
                        obj.insert(key.to_string(), Value::String(s.clone()));
                    }
                    Value::Null => {}
                    other => {
                        obj.insert(key.to_string(), Value::String(other.to_string()));
                    }
                }
            }
        }
        serde_json::to_string(&Value::Object(obj)).ok()
    }

    pub fn parse_snapshot(json_str: &str) -> Option<BTreeMap<String, Value>> {
        let val: Value = serde_json::from_str(json_str).ok()?;
        let obj = val.as_object()?;
        let mut out = BTreeMap::new();
        for key in PROFILE_KEYS {
            if let Some(v) = obj.get(key) {
                match v {
                    Value::Bool(b) => {
                        out.insert(key.to_string(), Value::Bool(*b));
                    }
                    Value::String(s) => {
                        out.insert(key.to_string(), Value::String(s.clone()));
                    }
                    other => {
                        out.insert(key.to_string(), Value::String(other.to_string()));
                    }
                }
            }
        }
        Some(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_dpi_auto_matches_kotlin_formula() {
        assert_eq!(213, video_dpi_auto(1280, 720));
        assert_eq!(319, video_dpi_auto(1920, 1080)); // 1080/720*213 = 319.5 -> 319
        assert_eq!(142, video_dpi_auto(800, 480));
        assert_eq!(120, video_dpi_auto(320, 240));
        assert_eq!(320, video_dpi_auto(2560, 1440));
    }

    #[test]
    fn profile_snapshot_filters_and_round_trips() {
        let mut prefs = BTreeMap::new();
        prefs.insert(
            "car_orientation".to_string(),
            Value::String("portrait".into()),
        );
        prefs.insert("video_dpi_auto".to_string(), Value::Bool(false));
        prefs.insert(
            "projection_mode".to_string(),
            Value::String("betterauto_cockpit".into()),
        );
        prefs.insert("shizuku_audio_router".to_string(), Value::Bool(true));
        prefs.insert(
            "night_mode_pref".to_string(),
            Value::String("auto_solar_ambient".into()),
        );
        prefs.insert("auto_brightness_curve".to_string(), Value::Bool(true));
        prefs.insert("unrelated_key".to_string(), Value::String("ignored".into()));
        let json = CarProfiles::snapshot_from_map(&prefs).unwrap();
        let parsed = CarProfiles::parse_snapshot(&json).unwrap();
        assert_eq!(
            Some(&Value::String("portrait".into())),
            parsed.get("car_orientation")
        );
        assert_eq!(Some(&Value::Bool(false)), parsed.get("video_dpi_auto"));
        assert_eq!(
            Some(&Value::String("betterauto_cockpit".into())),
            parsed.get("projection_mode")
        );
        assert_eq!(Some(&Value::Bool(true)), parsed.get("shizuku_audio_router"));
        assert_eq!(
            Some(&Value::String("auto_solar_ambient".into())),
            parsed.get("night_mode_pref")
        );
        assert!(!parsed.contains_key("unrelated_key"));
    }
}
