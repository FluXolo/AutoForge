//! JNI bindings exposing AA-Bridge Rust core crates to Android (`dev.caraalink.nativebridge.NativeBridge`).

pub mod aa_jni;
pub mod car_jni;
pub mod diag_jni;
pub mod jni_util;
pub mod policy_jni;
pub mod relay_jni;

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::PathBuf;
    use std::sync::Arc;
    use std::time::{SystemTime, UNIX_EPOCH};

    use aa_proto::identity::AaIdentity;
    use aa_proto::service_discovery::{AaResolution, ServiceDiscoveryConfig};
    use aa_proto::session::{AaSession, AaSessionCallbacks, AaSessionConfig};
    use carlink_proto::car_session::{CarSession, CarSessionCallbacks, DeviceInfo};

    use crate::aa_jni::{
        get_aa_session, insert_aa_session, is_allowed_aa_host, is_loopback_host, remove_aa_session,
        AaSessionConfigDto,
    };
    use crate::car_jni::{get_car_session, insert_car_session, remove_car_session, DeviceInfoDto};
    use crate::diag_jni::{clear_all_for_dir, get_or_create_logger, perf_stats};
    use crate::policy_jni::{
        parse_release_dto, resolve_discovery_json_helper, AaDisplayLayoutDto, ReleaseInfoDto,
        ResolveConfigInputDto, ServiceDiscoveryConfigDto,
    };

    struct DummyAaCb;
    impl AaSessionCallbacks for DummyAaCb {
        fn log(&self, _line: &str) {}
        fn log_bytes(&self, _direction: &str, _bytes: &[u8]) {}
        fn verbose_logging(&self) -> bool {
            false
        }
        fn hex_preview(&self, _data: &[u8]) -> String {
            String::new()
        }
        fn night_mode(&self) -> Option<bool> {
            None
        }
        fn resolve_discovery_config(&self) -> ServiceDiscoveryConfig {
            ServiceDiscoveryConfig::default()
        }
        fn on_established(&self) {}
        fn on_gave_up(&self) {}
        fn on_video_frame(&self, _timestamp_us: i64, _nal: &[u8]) {}
        fn on_audio_codec_config(&self, _csd0: &[u8]) {}
        fn on_audio_frame(&self, _frame: &[u8]) {}
        fn on_audio_stop(&self) {}
        fn on_mic_start(&self) {}
        fn on_mic_stop(&self) {}
    }

    struct DummyCarCb;
    impl CarSessionCallbacks for DummyCarCb {
        fn log(&self, _line: &str) {}
        fn log_bytes(&self, _dir: &str, _bytes: &[u8]) {}
        fn verbose_logging(&self) -> bool {
            false
        }
        fn hex_preview(&self, _data: &[u8]) -> String {
            String::new()
        }
        fn video_bitrate_kbps(&self) -> i32 {
            6000
        }
        fn query_gps_json(&self) -> Vec<u8> {
            Vec::new()
        }
        fn check_network_json(&self) -> Vec<u8> {
            Vec::new()
        }
        fn on_client_info(
            &self,
            _car_brand: Option<String>,
            _car_model: Option<String>,
            _car_id: Option<String>,
        ) {
        }
        fn on_configure_encoder(&self, _width: i32, _height: i32, _fps: i32, _bit_rate: i32) {}
        fn on_request_key_frame(&self) {}
        fn on_display_touch(&self, _action: i32, _x: f32, _y: f32) {}
        fn on_display_redraw(&self) {}
        fn on_close_aa(&self) {}
        fn on_streaming(&self) {}
        fn on_transport_closed(&self, _reason: &str) {}
        fn on_mirror_frame_stats(&self, _size: usize) {}
        fn on_mirror_frame_dropped(&self, _count: u64) {}
    }

    #[test]
    fn json_dtos_round_trip() {
        let aa_dto: AaSessionConfigDto = serde_json::from_str(
            r#"{"host":"127.0.0.1","port":5277,"maxAttempts":3,"preview":true}"#,
        )
        .unwrap();
        let aa_cfg = AaSessionConfig::from(&aa_dto);
        assert_eq!(aa_cfg.host, "127.0.0.1");
        assert_eq!(aa_cfg.port, 5277);
        assert_eq!(aa_cfg.max_attempts, 3);
        assert!(aa_cfg.preview);

        let dev_dto: DeviceInfoDto =
            serde_json::from_str(r#"{"brand":"Google","model":"Pixel","sdkInt":34}"#).unwrap();
        let dev = DeviceInfo::from(&dev_dto);
        assert_eq!(dev.brand, "Google");
        assert_eq!(dev.model, "Pixel");
        assert_eq!(dev.sdk_int, 34);

        let disc_raw = resolve_discovery_json_helper(
            r#"{"carWidth":1920,"carHeight":720,"autoCrop":true,"fillModeIsFit":true,"frameRateHz":60}"#,
        );
        let disc_dto: ServiceDiscoveryConfigDto = serde_json::from_str(&disc_raw).unwrap();
        let disc_cfg = ServiceDiscoveryConfig::from(&disc_dto);
        assert_eq!(disc_cfg.resolution, AaResolution::R1920X1080);
        assert_eq!(disc_cfg.height_margin, 360);
        assert!(disc_dto.description.contains("1920x1080@60fps"));

        let resolve_in = ResolveConfigInputDto {
            preview: false,
            custom_width: Some(1280),
            custom_height: Some(720),
            car_orientation_portrait: None,
            car_screen_is_portrait: None,
            car_width: 1280,
            car_height: 720,
            downscale_720p: false,
            frame_rate_hz: 30,
            dpi_auto: true,
            dpi_manual: 160,
            auto_crop: false,
            fill_mode_is_fit: true,
            phone_media_audio: false,
            prefer_pcm_audio: true,
            display_width_px: 1080,
            display_height_px: 2400,
            display_density_dpi: 420,
        };
        let resolve_json = serde_json::to_string(&resolve_in).unwrap();
        let resolved: ServiceDiscoveryConfigDto =
            serde_json::from_str(&resolve_discovery_json_helper(&resolve_json)).unwrap();
        assert!(resolved.prefer_pcm_audio);
        assert!(resolved.description.contains("audio=aa-pcm"));
        assert_eq!(resolved.video_width, 1280);
        assert_eq!(resolved.video_height, 720);

        let layout = AaDisplayLayoutDto {
            width: 1920,
            height: 1080,
        };
        let layout_round: AaDisplayLayoutDto =
            serde_json::from_str(&serde_json::to_string(&layout).unwrap()).unwrap();
        assert_eq!(layout, layout_round);

        let rel_body = r#"{
            "tag_name": "v2.1.0",
            "html_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/tag/v2.1.0",
            "assets": [
                {"name": "rustAAbridge-v2.1.0-universal.apk", "browser_download_url": "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.1.0/rustAAbridge-v2.1.0-universal.apk"}
            ]
        }"#;
        let rel_json = parse_release_dto(rel_body, "2.0.0").unwrap();
        let rel_dto: ReleaseInfoDto = serde_json::from_str(&rel_json).unwrap();
        assert_eq!(rel_dto.tag_name, "v2.1.0");
        assert_eq!(rel_dto.version, "2.1.0");
        assert_eq!(
            rel_dto.apk_url.as_deref(),
            Some("https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.1.0/rustAAbridge-v2.1.0-universal.apk")
        );

        let ui_xml = r#"<hierarchy><node text="Start head unit server" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[100,200][500,300]" /></hierarchy>"#;
        let dec = bridge_core::head_unit_ui::inspect_head_unit_ui(ui_xml, false);
        assert!(dec.aa_in_front);
        assert_eq!("tap_start", dec.action);
        assert_eq!((300, 250), (dec.tap_x, dec.tap_y));

        assert!(is_loopback_host("127.0.0.1"));
        assert!(is_loopback_host("::1"));
        assert!(is_loopback_host("[::1]"));
        assert!(is_loopback_host("localhost"));
        assert!(!is_loopback_host("192.168.1.50"));
        assert!(!is_loopback_host("example.com"));

        assert!(is_allowed_aa_host("127.0.0.1", false));
        assert!(!is_allowed_aa_host("192.168.43.1", false));
        assert!(is_allowed_aa_host("192.168.43.1", true));
        assert!(is_allowed_aa_host("10.0.0.5", true));
        assert!(!is_allowed_aa_host("8.8.8.8", true));
        assert!(!is_allowed_aa_host("example.com", true));
    }

    #[test]
    fn aa_and_car_handle_registries_manage_lifecycle() {
        let cert_path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../../app/src/main/assets/aa/headunit.crt");
        let key_path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../../app/src/main/assets/aa/headunit.key");
        let cert = fs::read(cert_path).unwrap();
        let key = fs::read(key_path).unwrap();
        let identity = AaIdentity::from_pem(&cert, &key, "").unwrap();

        let aa = AaSession::new(AaSessionConfig::default(), identity, Arc::new(DummyAaCb));
        let aa_handle = insert_aa_session(aa);
        assert!(aa_handle >= 1);
        assert!(get_aa_session(aa_handle).is_some());
        assert!(!get_aa_session(aa_handle).unwrap().is_connection_active());
        assert!(remove_aa_session(aa_handle).is_some());
        assert!(get_aa_session(aa_handle).is_none());

        let car = CarSession::new(DeviceInfo::default(), Arc::new(DummyCarCb));
        let car_handle = insert_car_session(car);
        assert!(car_handle >= 1);
        assert!(!get_car_session(car_handle).unwrap().is_released());
        let removed_car = remove_car_session(car_handle).unwrap();
        removed_car.stop();
        assert!(removed_car.is_released());
        assert!(get_car_session(car_handle).is_none());
    }

    #[test]
    fn diag_registry_and_perf_stats_work() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("aabridge_jni_diag_{nanos}"));
        let dir_str = dir.to_string_lossy().into_owned();

        let logger = get_or_create_logger(&dir_str).expect("logger");
        logger.log("JNI", "hello from jni test");
        let file = logger.latest_log_file().expect("latest file");
        let text = fs::read_to_string(file).unwrap();
        assert!(text.contains("[JNI] hello from jni test"));

        clear_all_for_dir(&dir_str);
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 0);
        let _ = fs::remove_dir_all(&dir);

        perf_stats().reset();
        assert_eq!(perf_stats().summary(), "No active stream");
    }
}
