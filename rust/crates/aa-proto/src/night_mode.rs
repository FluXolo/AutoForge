//! Astronomical Almanac solar elevation & Schmitt-trigger ambient light / headlight
//! auto-brightness curve engine (`NightMode.kt` & `DayNightController.kt`).

/// Standard sunset/sunrise solar altitude accounting for atmospheric refraction & solar disc.
pub const SUNSET_ALTITUDE_DEG: f64 = -0.833;
/// Civil twilight upper bound (+6° golden hour transition start).
pub const TWILIGHT_START_DEG: f64 = 6.0;
/// Civil twilight lower bound (-6° full night dimming).
pub const TWILIGHT_END_DEG: f64 = -6.0;
/// Maximum anti-glare night dimming scrim alpha (0.0 = full brightness, 0.38 = comfortable night).
pub const MAX_NIGHT_DIM_ALPHA: f32 = 0.36;

/// Sun altitude in degrees using the low-precision Astronomical Almanac formula.
pub fn solar_altitude_deg(latitude: f64, longitude: f64, epoch_millis: i64) -> f64 {
    let n = (epoch_millis as f64) / 86_400_000.0 + 2_440_587.5 - 2_451_545.0;
    let mean_longitude = 280.460 + 0.985_647_4 * n;
    let anomaly = (357.528 + 0.985_600_3 * n).to_radians();
    let ecliptic_longitude =
        (mean_longitude + 1.915 * anomaly.sin() + 0.020 * (2.0 * anomaly).sin()).to_radians();
    let obliquity = (23.439 - 0.000_000_4 * n).to_radians();
    let declination = (obliquity.sin() * ecliptic_longitude.sin()).asin();
    let right_ascension = (obliquity.cos() * ecliptic_longitude.sin())
        .atan2(ecliptic_longitude.cos())
        .to_degrees();
    let sidereal_degrees = (18.697_374_558 + 24.065_709_824_419_08 * n) * 15.0;
    let hour_angle = (sidereal_degrees + longitude - right_ascension).to_radians();
    let lat = latitude.to_radians();
    let sin_alt = (lat.sin() * declination.sin()
        + lat.cos() * declination.cos() * hour_angle.cos())
    .clamp(-1.0, 1.0);
    sin_alt.asin().to_degrees()
}

/// Sun below standard sunset altitude (-0.833 deg).
pub fn is_night(latitude: f64, longitude: f64, epoch_millis: i64) -> bool {
    solar_altitude_deg(latitude, longitude, epoch_millis) < SUNSET_ALTITUDE_DEG
}

#[derive(Debug, Clone, PartialEq)]
pub struct AutoBrightnessDecision {
    pub is_night: bool,
    pub dim_alpha: f32,
    pub solar_altitude_deg: f64,
    pub source: String,
}

/// Evaluates combined day/night state and smooth anti-glare dimming alpha (`0.0..=0.36`).
///
/// Priority:
/// 1. Car headlight state (`car_night`) if reported & trusted.
/// 2. Ambient light sensor (`ambient_lux`) with Schmitt-trigger hysteresis:
///    - Drops into dark mode when `lux <= lux_threshold` (tunnels, underground garages, dusk).
///    - Exits dark mode only when `lux >= lux_threshold * 2.5` (prevents streetlight/overpass flicker).
///    - Mid-band (`threshold..threshold*2.5`) preserves `previous_night` if solar agrees or holds state.
/// 3. Astronomical solar elevation (`lat`/`lon`) with smooth cosine twilight dim curve `+6° -> -6°`.
/// 4. Local clock hour fallback (`19..24` or `0..6`) when neither GPS nor sensor is available.
#[allow(clippy::too_many_arguments)]
pub fn evaluate_auto_brightness(
    lat: Option<f64>,
    lon: Option<f64>,
    epoch_millis: i64,
    local_hour: i32,
    ambient_lux: Option<f32>,
    lux_threshold: f32,
    car_night: Option<bool>,
    previous_night: bool,
    curve_enabled: bool,
) -> AutoBrightnessDecision {
    let solar_alt = match (lat, lon) {
        (Some(la), Some(lo)) if la.is_finite() && lo.is_finite() => {
            solar_altitude_deg(la, lo, epoch_millis)
        }
        _ => f64::NAN,
    };
    let solar_night = if solar_alt.is_finite() {
        solar_alt < SUNSET_ALTITUDE_DEG
    } else {
        !(6..19).contains(&local_hour)
    };

    let thresh = lux_threshold.clamp(5.0, 200.0);
    let exit_thresh = thresh * 2.5;

    let (is_night_out, source) = if let Some(cn) = car_night {
        (cn, "car_headlights")
    } else if let Some(lux) = ambient_lux.filter(|v| v.is_finite() && *v >= 0.0) {
        if lux <= thresh {
            (true, "ambient_dark")
        } else if lux >= exit_thresh {
            (false, "ambient_bright")
        } else if previous_night {
            (true, "ambient_hold_night")
        } else if solar_night {
            (true, "solar_night")
        } else {
            (false, "ambient_hold_day")
        }
    } else if solar_alt.is_finite() {
        if solar_night {
            (true, "solar_night")
        } else if solar_alt < TWILIGHT_START_DEG {
            (false, "solar_twilight")
        } else {
            (false, "solar_day")
        }
    } else if solar_night {
        (true, "clock_night")
    } else {
        (false, "clock_day")
    };

    let dim_alpha = if !curve_enabled {
        0.0
    } else {
        // Compute smooth solar twilight dim factor: 0.0 above +6 deg, smoothly ramping to 1.0 below -6 deg.
        let solar_factor = if solar_alt.is_finite() {
            let t = ((TWILIGHT_START_DEG - solar_alt) / (TWILIGHT_START_DEG - TWILIGHT_END_DEG))
                .clamp(0.0, 1.0);
            // Smoothstep 3t^2 - 2t^3 for natural eye adaptation at dusk/dawn.
            (t * t * (3.0 - 2.0 * t)) as f32
        } else if is_night_out {
            1.0
        } else {
            0.0
        };

        // Ambient lux factor: 1.0 at <= 2 lux (pitch dark), 0.0 above exit_thresh.
        let lux_factor = ambient_lux
            .filter(|v| v.is_finite() && *v >= 0.0)
            .map(|lux| {
                if lux <= 2.0 {
                    1.0
                } else if lux >= exit_thresh {
                    0.0
                } else {
                    (1.0 - (lux - 2.0) / (exit_thresh - 2.0)).clamp(0.0, 1.0)
                }
            });

        let combined = match (car_night, lux_factor) {
            (Some(true), Some(lf)) => lf.max(0.75),
            (Some(true), None) => 0.85,
            (Some(false), _) => 0.0,
            (None, Some(lf)) => {
                if is_night_out {
                    lf.max(solar_factor * 0.85)
                } else {
                    (solar_factor * 0.35).min(lf)
                }
            }
            (None, None) => {
                if is_night_out {
                    solar_factor.max(0.70)
                } else {
                    solar_factor * 0.30
                }
            }
        };
        ((combined * MAX_NIGHT_DIM_ALPHA * 100.0).round() / 100.0).clamp(0.0, MAX_NIGHT_DIM_ALPHA)
    };

    AutoBrightnessDecision {
        is_night: is_night_out,
        dim_alpha,
        solar_altitude_deg: if solar_alt.is_finite() {
            (solar_alt * 100.0).round() / 100.0
        } else {
            0.0
        },
        source: source.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cairo_ms(hour: i64, minute: i64) -> i64 {
        let utc_midnight_ms = 20_764i64 * 86_400_000;
        let cairo_offset_ms = 2 * 3_600_000;
        utc_midnight_ms + (hour * 3_600_000 + minute * 60_000) - cairo_offset_ms
    }

    #[test]
    fn flips_within_minutes_of_cairo_real_sunrise_and_sunset() {
        let cases = [
            (6, 6, true),
            (6, 20, false),
            (12, 0, false),
            (16, 56, false),
            (17, 10, true),
            (23, 0, true),
        ];
        for (h, m, expected) in cases {
            assert_eq!(
                expected,
                is_night(30.04, 31.24, cairo_ms(h, m)),
                "mismatch at {h:02}:{m:02}"
            );
        }
    }

    #[test]
    fn ambient_lux_hysteresis_handles_tunnels_and_prevents_flicker() {
        // Bright noon in Cairo, entering dark tunnel (8 lux <= 25 lux threshold)
        let tunnel = evaluate_auto_brightness(
            Some(30.04),
            Some(31.24),
            cairo_ms(12, 0),
            12,
            Some(8.0),
            25.0,
            None,
            false,
            true,
        );
        assert!(tunnel.is_night);
        assert_eq!(tunnel.source, "ambient_dark");
        assert!(tunnel.dim_alpha > 0.20);

        // Passing under a 45 lux streetlight inside tunnel (between 25 and 62.5) stays dark!
        let hold = evaluate_auto_brightness(
            Some(30.04),
            Some(31.24),
            cairo_ms(12, 0),
            12,
            Some(45.0),
            25.0,
            None,
            true,
            true,
        );
        assert!(hold.is_night);
        assert_eq!(hold.source, "ambient_hold_night");

        // Exiting tunnel into daylight (250 lux >= 62.5) switches cleanly back to day!
        let exit = evaluate_auto_brightness(
            Some(30.04),
            Some(31.24),
            cairo_ms(12, 0),
            12,
            Some(250.0),
            25.0,
            None,
            true,
            true,
        );
        assert!(!exit.is_night);
        assert_eq!(exit.source, "ambient_bright");
        assert_eq!(exit.dim_alpha, 0.0);
    }

    #[test]
    fn car_headlights_override_ambient_and_solar() {
        let on = evaluate_auto_brightness(
            Some(30.04),
            Some(31.24),
            cairo_ms(12, 0),
            12,
            Some(500.0),
            25.0,
            Some(true),
            false,
            true,
        );
        assert!(on.is_night);
        assert_eq!(on.source, "car_headlights");
        assert!(on.dim_alpha >= 0.25);

        let off = evaluate_auto_brightness(
            Some(30.04),
            Some(31.24),
            cairo_ms(22, 0),
            22,
            Some(2.0),
            25.0,
            Some(false),
            true,
            true,
        );
        assert!(!off.is_night);
        assert_eq!(off.dim_alpha, 0.0);
    }
}
