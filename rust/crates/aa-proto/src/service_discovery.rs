//! Head-unit `SERVICE_DISCOVERY_RESPONSE` builder and resolution/margin geometry.

use crate::protobuf::ProtobufWriter;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AaResolution {
    R800X480,
    R1280X720,
    R1920X1080,
    R2560X1440,
    R3840X2160,
    R720X1280,
    R1080X1920,
    R1440X2560,
    R2160X3840,
}

impl AaResolution {
    pub const ALL: [AaResolution; 9] = [
        Self::R800X480,
        Self::R1280X720,
        Self::R1920X1080,
        Self::R2560X1440,
        Self::R3840X2160,
        Self::R720X1280,
        Self::R1080X1920,
        Self::R1440X2560,
        Self::R2160X3840,
    ];

    pub fn protocol_value(self) -> i32 {
        match self {
            Self::R800X480 => 1,
            Self::R1280X720 => 2,
            Self::R1920X1080 => 3,
            Self::R2560X1440 => 4,
            Self::R3840X2160 => 5,
            Self::R720X1280 => 6,
            Self::R1080X1920 => 7,
            Self::R1440X2560 => 8,
            Self::R2160X3840 => 9,
        }
    }

    pub fn width(self) -> i32 {
        match self {
            Self::R800X480 => 800,
            Self::R1280X720 => 1280,
            Self::R1920X1080 => 1920,
            Self::R2560X1440 => 2560,
            Self::R3840X2160 => 3840,
            Self::R720X1280 => 720,
            Self::R1080X1920 => 1080,
            Self::R1440X2560 => 1440,
            Self::R2160X3840 => 2160,
        }
    }

    pub fn height(self) -> i32 {
        match self {
            Self::R800X480 => 480,
            Self::R1280X720 => 720,
            Self::R1920X1080 => 1080,
            Self::R2560X1440 => 1440,
            Self::R3840X2160 => 2160,
            Self::R720X1280 => 1280,
            Self::R1080X1920 => 1920,
            Self::R1440X2560 => 2560,
            Self::R2160X3840 => 3840,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServiceDiscoveryConfig {
    pub resolution: AaResolution,
    pub frame_rate: i32,
    pub density: i32,
    pub touch_width: i32,
    pub touch_height: i32,
    pub width_margin: i32,
    pub height_margin: i32,
    pub display_name: String,
    pub driver_position: i32,
    pub phone_media_audio: bool,
    pub prefer_pcm_audio: bool,
}

impl Default for ServiceDiscoveryConfig {
    fn default() -> Self {
        Self {
            resolution: AaResolution::R1920X1080,
            frame_rate: AaServiceDiscovery::FPS_30,
            density: 160,
            touch_width: 1920,
            touch_height: 720,
            width_margin: 0,
            height_margin: 0,
            display_name: "AutoForge".to_string(),
            driver_position: AaServiceDiscovery::DRIVER_POSITION_LEFT,
            phone_media_audio: false,
            prefer_pcm_audio: false,
        }
    }
}

/// Inputs required by `resolve_config` (pure equivalent of `AaServiceDiscovery.configFromSettings`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolveConfigInput {
    pub preview: bool,
    pub custom_wh: Option<(i32, i32)>,
    pub car_orientation_portrait: Option<bool>,
    pub car_screen_is_portrait: Option<bool>,
    pub car_width: i32,
    pub car_height: i32,
    pub downscale_720p: bool,
    pub frame_rate_hz: i32,
    pub dpi_auto: bool,
    pub dpi_manual: i32,
    pub auto_crop: bool,
    pub fill_mode_is_fit: bool,
    pub phone_media_audio: bool,
    pub prefer_pcm_audio: bool,
    pub display_width_px: i32,
    pub display_height_px: i32,
    pub display_density_dpi: i32,
}

pub struct AaServiceDiscovery;

impl AaServiceDiscovery {
    pub const FPS_60: i32 = 1;
    pub const FPS_30: i32 = 2;

    pub const CODEC_AUDIO_PCM: i32 = 1;
    pub const CODEC_AUDIO_AAC_LC: i32 = 2;
    pub const CODEC_VIDEO_H264_BP: i32 = 3;

    pub const AUDIO_STREAM_SYSTEM: i32 = 2;
    pub const AUDIO_STREAM_MEDIA: i32 = 3;

    pub const KEYCODE_BACK: i32 = 4;
    pub const KEYCODE_MEDIA_PLAY_PAUSE: i32 = 85;
    pub const KEYCODE_MEDIA_NEXT: i32 = 87;
    pub const KEYCODE_MEDIA_PREVIOUS: i32 = 88;
    pub const KEYCODE_VOICE_ASSIST: i32 = 231;

    pub const DRIVER_POSITION_LEFT: i32 = 0;

    pub const SENSOR_LOCATION: i32 = 1;
    pub const SENSOR_SPEED: i32 = 3;
    pub const SENSOR_PARKING_BRAKE: i32 = 7;
    pub const SENSOR_GEAR: i32 = 8;
    pub const SENSOR_NIGHT_MODE: i32 = 10;
    pub const SENSOR_DRIVING_STATUS_DATA: i32 = 13;

    pub const CHANNEL_MEDIA_SINK_VIDEO: i32 = 3;
    pub const CHANNEL_MEDIA_SINK_MEDIA_AUDIO: i32 = 4;
    pub const CHANNEL_SENSOR: i32 = 1;
    pub const CHANNEL_MEDIA_SOURCE_MICROPHONE: i32 = 9;
    pub const CHANNEL_MEDIA_PLAYBACK_STATUS: i32 = 13;
    pub const CHANNEL_PHONE_STATUS: i32 = 14;
    pub const CHANNEL_MEDIA_BROWSER: i32 = 15;
    pub const CHANNEL_VENDOR_EXTENSION: i32 = 16;
    pub const CHANNEL_GENERIC_NOTIFICATION: i32 = 17;
    pub const CHANNEL_WIFI_PROJECTION: i32 = 18;
    pub const CHANNEL_INPUT_SOURCE: i32 = 8;

    const ASPECT_EPSILON: f32 = 0.01;

    pub fn resolve_config(input: &ResolveConfigInput) -> ServiceDiscoveryConfig {
        let portrait = if input.preview && input.custom_wh.is_none() {
            input.display_height_px >= input.display_width_px
        } else if let Some((cw, ch)) = input.custom_wh {
            ch > cw
        } else {
            match input.car_orientation_portrait {
                Some(p) => p,
                None => input.car_screen_is_portrait.unwrap_or(false),
            }
        };

        let default_res = if input.downscale_720p {
            if portrait {
                AaResolution::R720X1280
            } else {
                AaResolution::R1280X720
            }
        } else if portrait {
            AaResolution::R1080X1920
        } else {
            AaResolution::R1920X1080
        };

        let candidates = AaResolution::ALL
            .into_iter()
            .filter(|r| (r.height() > r.width()) == portrait);

        let resolution = if let Some((w, h)) = input.custom_wh {
            let target_px = (w as i64) * (h as i64);
            candidates
                .min_by_key(|r| ((r.width() as i64) * (r.height() as i64) - target_px).abs())
                .unwrap_or(default_res)
        } else if input.preview {
            let target_px = (input.display_width_px as i64) * (input.display_height_px as i64);
            candidates
                .min_by_key(|r| ((r.width() as i64) * (r.height() as i64) - target_px).abs())
                .unwrap_or(default_res)
        } else {
            default_res
        };

        let frame_rate = if input.frame_rate_hz >= 60 {
            Self::FPS_60
        } else {
            Self::FPS_30
        };

        let density = if input.preview && input.dpi_auto {
            input.display_density_dpi
        } else if input.dpi_auto {
            let short_side = resolution.width().min(resolution.height()) as f32;
            ((short_side / 720.0) * 213.0).clamp(120.0, 320.0) as i32
        } else {
            input.dpi_manual
        };

        let (width_margin, height_margin) = if input.auto_crop && input.fill_mode_is_fit {
            Self::auto_margin(resolution, input.car_width, input.car_height)
        } else {
            (0, 0)
        };

        ServiceDiscoveryConfig {
            resolution,
            frame_rate,
            density,
            touch_width: (resolution.width() - width_margin).max(1),
            touch_height: (resolution.height() - height_margin).max(1),
            width_margin,
            height_margin,
            display_name: "AutoForge".to_string(),
            driver_position: Self::DRIVER_POSITION_LEFT,
            phone_media_audio: input.phone_media_audio,
            prefer_pcm_audio: input.prefer_pcm_audio,
        }
    }

    pub fn auto_margin(resolution: AaResolution, car_width: i32, car_height: i32) -> (i32, i32) {
        if car_width <= 0 || car_height <= 0 {
            return (0, 0);
        }
        let car_aspect = car_width as f32 / car_height as f32;
        let res_aspect = resolution.width() as f32 / resolution.height() as f32;
        if res_aspect > car_aspect + Self::ASPECT_EPSILON {
            let desired_width = (resolution.height() as f32 * car_aspect) as i32;
            ((resolution.width() - desired_width).max(0), 0)
        } else if res_aspect < car_aspect - Self::ASPECT_EPSILON {
            let desired_height = (resolution.width() as f32 / car_aspect) as i32;
            (0, (resolution.height() - desired_height).max(0))
        } else {
            (0, 0)
        }
    }

    pub fn build(config: &ServiceDiscoveryConfig) -> Vec<u8> {
        let video_config = ProtobufWriter::new()
            .int(1, config.resolution.protocol_value())
            .int(2, config.frame_rate)
            .int(3, config.width_margin)
            .int(4, config.height_margin)
            .int(5, config.density)
            .int(10, Self::CODEC_VIDEO_H264_BP)
            .build();

        let media_sink = ProtobufWriter::new()
            .int(1, Self::CODEC_VIDEO_H264_BP)
            .bool(5, true)
            .message(4, &video_config)
            .build();

        let touchscreen = ProtobufWriter::new()
            .int(1, config.touch_width)
            .int(2, config.touch_height)
            .build();

        let input_source = ProtobufWriter::new()
            .int(1, Self::KEYCODE_BACK)
            .int(1, Self::KEYCODE_MEDIA_PLAY_PAUSE)
            .int(1, Self::KEYCODE_MEDIA_NEXT)
            .int(1, Self::KEYCODE_MEDIA_PREVIOUS)
            .int(1, Self::KEYCODE_VOICE_ASSIST)
            .message(2, &touchscreen)
            .build();

        let audio_config = ProtobufWriter::new()
            .int(
                1,
                if config.phone_media_audio {
                    16_000
                } else {
                    48_000
                },
            )
            .int(2, 16)
            .int(3, if config.phone_media_audio { 1 } else { 2 })
            .build();

        let audio_sink = ProtobufWriter::new()
            .int(
                1,
                if config.phone_media_audio || config.prefer_pcm_audio {
                    Self::CODEC_AUDIO_PCM
                } else {
                    Self::CODEC_AUDIO_AAC_LC
                },
            )
            .int(
                2,
                if config.phone_media_audio {
                    Self::AUDIO_STREAM_SYSTEM
                } else {
                    Self::AUDIO_STREAM_MEDIA
                },
            )
            .message(3, &audio_config)
            .build();

        let audio_service = ProtobufWriter::new()
            .int(1, Self::CHANNEL_MEDIA_SINK_MEDIA_AUDIO)
            .message(3, &audio_sink)
            .build();

        let video_service = ProtobufWriter::new()
            .int(1, Self::CHANNEL_MEDIA_SINK_VIDEO)
            .message(3, &media_sink)
            .build();

        let input_service = ProtobufWriter::new()
            .int(1, Self::CHANNEL_INPUT_SOURCE)
            .message(4, &input_source)
            .build();

        let ping = ProtobufWriter::new()
            .int(1, 3000)
            .int(2, 1000)
            .int(3, 200)
            .int(4, 5)
            .build();
        let connection_config = ProtobufWriter::new().message(1, &ping).build();

        let head_unit_info = ProtobufWriter::new()
            .string(1, "AutoForge")
            .string(2, "Universal")
            .string(3, "2026")
            .string(4, "autoforge")
            .string(5, "AutoForge")
            .string(6, "AutoForge")
            .string(7, "1")
            .string(8, "0.1.0")
            .build();

        let sensors = ProtobufWriter::new()
            .message(
                1,
                &ProtobufWriter::new()
                    .int(1, Self::SENSOR_DRIVING_STATUS_DATA)
                    .build(),
            )
            .message(1, &ProtobufWriter::new().int(1, Self::SENSOR_SPEED).build())
            .message(
                1,
                &ProtobufWriter::new()
                    .int(1, Self::SENSOR_PARKING_BRAKE)
                    .build(),
            )
            .message(1, &ProtobufWriter::new().int(1, Self::SENSOR_GEAR).build())
            .message(
                1,
                &ProtobufWriter::new()
                    .int(1, Self::SENSOR_NIGHT_MODE)
                    .build(),
            )
            .build();
        let sensor_service = ProtobufWriter::new()
            .int(1, Self::CHANNEL_SENSOR)
            .message(2, &sensors)
            .build();

        let mic_audio_config = ProtobufWriter::new()
            .int(1, 16_000)
            .int(2, 16)
            .int(3, 1)
            .build();
        let mic_service = ProtobufWriter::new()
            .int(1, Self::CODEC_AUDIO_PCM)
            .message(2, &mic_audio_config)
            .build();
        let microphone_service = ProtobufWriter::new()
            .int(1, Self::CHANNEL_MEDIA_SOURCE_MICROPHONE)
            .message(5, &mic_service)
            .build();

        let empty_services = [
            (Self::CHANNEL_MEDIA_PLAYBACK_STATUS, 9),
            (Self::CHANNEL_PHONE_STATUS, 10),
            (Self::CHANNEL_MEDIA_BROWSER, 11),
            (Self::CHANNEL_GENERIC_NOTIFICATION, 13),
            (Self::CHANNEL_WIFI_PROJECTION, 14),
        ];

        let vendor_extension = ProtobufWriter::new()
            .string(1, &config.display_name)
            .build();
        let vendor_service = ProtobufWriter::new()
            .int(1, Self::CHANNEL_VENDOR_EXTENSION)
            .message(12, &vendor_extension)
            .build();

        let mut builder = ProtobufWriter::new()
            .message(1, &video_service)
            .message(1, &audio_service)
            .message(1, &input_service)
            .message(1, &sensor_service)
            .message(1, &microphone_service);

        for (ch, field) in empty_services {
            let svc = ProtobufWriter::new().int(1, ch).message(field, &[]).build();
            builder = builder.message(1, &svc);
        }

        builder
            .message(1, &vendor_service)
            .int(6, config.driver_position)
            .string(14, &config.display_name)
            .bool(15, false)
            .message(16, &connection_config)
            .message(17, &head_unit_info)
            .build()
    }

    pub fn describe(config: &ServiceDiscoveryConfig) -> String {
        let fps = if config.frame_rate == Self::FPS_60 {
            60
        } else {
            30
        };
        let audio = if config.phone_media_audio {
            "phone"
        } else if config.prefer_pcm_audio {
            "aa-pcm"
        } else {
            "aa-media"
        };
        format!(
            "video={}x{}@{}fps h264bp density={}, touch={}x{}, name='{}', audio={}",
            config.resolution.width(),
            config.resolution.height(),
            fps,
            config.density,
            config.touch_width,
            config.touch_height,
            config.display_name,
            audio
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protobuf::parse_fields;

    #[test]
    fn this_car_1920x720_crops_height_off_1920x1080() {
        let (wm, hm) = AaServiceDiscovery::auto_margin(AaResolution::R1920X1080, 1920, 720);
        assert_eq!((0, 360), (wm, hm));
    }

    #[test]
    fn resolution_wider_than_car_crops_width() {
        let (wm, hm) = AaServiceDiscovery::auto_margin(AaResolution::R1280X720, 720, 720);
        assert_eq!((560, 0), (wm, hm));
    }

    #[test]
    fn exact_aspect_match_needs_no_crop() {
        let (wm, hm) = AaServiceDiscovery::auto_margin(AaResolution::R1280X720, 1280, 720);
        assert_eq!((0, 0), (wm, hm));
    }

    #[test]
    fn phone_plays_audio_mode_declares_16khz_mono_system_sink() {
        let cfg = ServiceDiscoveryConfig {
            phone_media_audio: true,
            ..Default::default()
        };
        let response = parse_fields(&AaServiceDiscovery::build(&cfg)).unwrap();
        let audio_svc = response
            .iter()
            .filter(|f| f.number == 1)
            .map(|f| parse_fields(f.bytes.as_deref().unwrap()).unwrap())
            .find(|svc| {
                svc.iter().any(|f| {
                    f.number == 1
                        && f.varint == AaServiceDiscovery::CHANNEL_MEDIA_SINK_MEDIA_AUDIO as u64
                })
            })
            .unwrap();
        let sink = parse_fields(
            audio_svc
                .iter()
                .find(|f| f.number == 3)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
        )
        .unwrap();
        let audio_cfg = parse_fields(
            sink.iter()
                .find(|f| f.number == 3)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
        )
        .unwrap();

        assert_eq!(
            AaServiceDiscovery::AUDIO_STREAM_SYSTEM as u64,
            sink.iter().find(|f| f.number == 2).unwrap().varint
        );
        assert_eq!(
            (16_000, 1),
            (
                audio_cfg.iter().find(|f| f.number == 1).unwrap().varint,
                audio_cfg.iter().find(|f| f.number == 3).unwrap().varint,
            )
        );
    }

    #[test]
    fn prefer_pcm_audio_declares_48khz_stereo_pcm_media_sink() {
        let cfg = ServiceDiscoveryConfig {
            phone_media_audio: false,
            prefer_pcm_audio: true,
            ..Default::default()
        };
        let response = parse_fields(&AaServiceDiscovery::build(&cfg)).unwrap();
        let audio_svc = response
            .iter()
            .filter(|f| f.number == 1)
            .map(|f| parse_fields(f.bytes.as_deref().unwrap()).unwrap())
            .find(|svc| {
                svc.iter().any(|f| {
                    f.number == 1
                        && f.varint == AaServiceDiscovery::CHANNEL_MEDIA_SINK_MEDIA_AUDIO as u64
                })
            })
            .unwrap();
        let sink = parse_fields(
            audio_svc
                .iter()
                .find(|f| f.number == 3)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
        )
        .unwrap();
        let audio_cfg = parse_fields(
            sink.iter()
                .find(|f| f.number == 3)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
        )
        .unwrap();
        assert_eq!(
            AaServiceDiscovery::CODEC_AUDIO_PCM as u64,
            sink.iter().find(|f| f.number == 1).unwrap().varint
        );
        assert_eq!(
            AaServiceDiscovery::AUDIO_STREAM_MEDIA as u64,
            sink.iter().find(|f| f.number == 2).unwrap().varint
        );
        assert_eq!(
            (48_000, 2),
            (
                audio_cfg.iter().find(|f| f.number == 1).unwrap().varint,
                audio_cfg.iter().find(|f| f.number == 3).unwrap().varint,
            )
        );
        assert!(AaServiceDiscovery::describe(&cfg).contains("audio=aa-pcm"));
    }

    #[test]
    fn unknown_car_dimensions_means_no_crop() {
        let (wm, hm) = AaServiceDiscovery::auto_margin(AaResolution::R1920X1080, 0, 0);
        assert_eq!((0, 0), (wm, hm));
    }

    #[test]
    fn service_discovery_advertises_parked_sensors() {
        let cfg = ServiceDiscoveryConfig::default();
        let response = parse_fields(&AaServiceDiscovery::build(&cfg)).unwrap();
        let sensor_svc = response
            .iter()
            .filter(|f| f.number == 1)
            .map(|f| parse_fields(f.bytes.as_deref().unwrap()).unwrap())
            .find(|svc| {
                svc.iter()
                    .any(|f| f.number == 1 && f.varint == AaServiceDiscovery::CHANNEL_SENSOR as u64)
            })
            .unwrap();
        let sensors_msg = parse_fields(
            sensor_svc
                .iter()
                .find(|f| f.number == 2)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
        )
        .unwrap();
        let types: Vec<i32> = sensors_msg
            .iter()
            .filter(|f| f.number == 1)
            .filter_map(|f| parse_fields(f.bytes.as_deref()?).ok())
            .filter_map(|fs| {
                fs.into_iter()
                    .find(|f| f.number == 1)
                    .map(|f| f.varint as i32)
            })
            .collect();
        for expected in [
            AaServiceDiscovery::SENSOR_DRIVING_STATUS_DATA,
            AaServiceDiscovery::SENSOR_SPEED,
            AaServiceDiscovery::SENSOR_PARKING_BRAKE,
            AaServiceDiscovery::SENSOR_GEAR,
            AaServiceDiscovery::SENSOR_NIGHT_MODE,
        ] {
            assert!(
                types.contains(&expected),
                "missing sensor {expected} in {types:?}"
            );
        }
        assert!(
            !types.contains(&AaServiceDiscovery::SENSOR_LOCATION),
            "SENSOR_LOCATION should not be advertised without real HU GPS"
        );

        let input_svc = response
            .iter()
            .filter(|f| f.number == 1)
            .map(|f| parse_fields(f.bytes.as_deref().unwrap()).unwrap())
            .find(|svc| {
                svc.iter().any(|f| {
                    f.number == 1 && f.varint == AaServiceDiscovery::CHANNEL_INPUT_SOURCE as u64
                })
            })
            .unwrap();
        let input_cfg = parse_fields(
            input_svc
                .iter()
                .find(|f| f.number == 4)
                .unwrap()
                .bytes
                .as_deref()
                .unwrap(),
        )
        .unwrap();
        let keycodes: Vec<i32> = input_cfg
            .iter()
            .filter(|f| f.number == 1)
            .map(|f| f.varint as i32)
            .collect();
        for kc in [
            AaServiceDiscovery::KEYCODE_BACK,
            AaServiceDiscovery::KEYCODE_MEDIA_PLAY_PAUSE,
            AaServiceDiscovery::KEYCODE_MEDIA_NEXT,
            AaServiceDiscovery::KEYCODE_MEDIA_PREVIOUS,
            AaServiceDiscovery::KEYCODE_VOICE_ASSIST,
        ] {
            assert!(keycodes.contains(&kc), "missing keycode {kc}");
        }
    }
}
