//! Built-in One-Tap Drive Health Report statistical aggregator and grading engine.
//!
//! Uses Welford's online algorithm to compute bitrate stability (`stddev / mean`) with O(1)
//! memory and zero allocations per sample, plus deterministic health scoring (`0..100` ->
//! `A+` / `A` / `B` / `C` / `D`) and actionable diagnostic tips.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DriveHealthSampleInput {
    pub car_name: String,
    pub link_type: String,
    pub projection_mode: String,
    pub audio_mode: String,
    pub started_at_ms: i64,
    pub ended_at_ms: i64,
    pub frames_encoded: u64,
    pub frames_sent: u64,
    pub frames_dropped: u64,
    pub keyframes_requested: u64,
    pub aa_reconnects: u64,
    pub usb_reconnects: u64,
    pub audio_underruns: u64,
    pub bitrate_samples_kbps: Vec<f64>,
    pub fps_samples: Vec<f64>,
    pub start_temp_c: f64,
    pub peak_temp_c: f64,
    pub peak_thermal_status: i32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DriveHealthReport {
    pub car_name: String,
    pub link_type: String,
    pub projection_mode: String,
    pub audio_mode: String,
    pub started_at_ms: i64,
    pub ended_at_ms: i64,
    pub duration_sec: u64,
    pub frames_encoded: u64,
    pub frames_sent: u64,
    pub frames_dropped: u64,
    pub drop_rate_pct: f64,
    pub keyframes_requested: u64,
    pub aa_reconnects: u64,
    pub usb_reconnects: u64,
    pub audio_underruns: u64,
    pub avg_kbps: f64,
    pub min_kbps: f64,
    pub max_kbps: f64,
    pub stability_pct: f64,
    pub avg_fps: f64,
    pub start_temp_c: f64,
    pub peak_temp_c: f64,
    pub peak_thermal_status: i32,
    pub thermal_headroom: String,
    pub score: i32,
    pub grade: String,
    pub tip: String,
}

fn round1(v: f64) -> f64 {
    (v * 10.0).round() / 10.0
}

fn round2(v: f64) -> f64 {
    (v * 100.0).round() / 100.0
}

/// Welford online mean + population standard deviation for positive bitrate samples.
fn bitrate_stats(samples: &[f64]) -> (f64, f64, f64, f64) {
    let mut n = 0u64;
    let mut mean = 0.0f64;
    let mut m2 = 0.0f64;
    let mut min_v = f64::INFINITY;
    let mut max_v = 0.0f64;

    for &x in samples {
        if !x.is_finite() || x <= 0.0 {
            continue;
        }
        n += 1;
        if x < min_v {
            min_v = x;
        }
        if x > max_v {
            max_v = x;
        }
        let delta = x - mean;
        mean += delta / (n as f64);
        let delta2 = x - mean;
        m2 += delta * delta2;
    }

    if n == 0 {
        return (0.0, 0.0, 0.0, 100.0);
    }
    let stddev = (m2 / (n as f64)).sqrt();
    let cv = if mean > 1.0 { stddev / mean } else { 0.0 };
    let stability = ((1.0 - cv) * 100.0).clamp(0.0, 100.0);
    (
        round1(mean),
        round1(min_v),
        round1(max_v),
        round1(stability),
    )
}

fn mean_positive(samples: &[f64]) -> f64 {
    let mut sum = 0.0f64;
    let mut n = 0u64;
    for &x in samples {
        if x.is_finite() && x > 0.0 {
            sum += x;
            n += 1;
        }
    }
    if n == 0 {
        0.0
    } else {
        round1(sum / n as f64)
    }
}

pub fn thermal_headroom_label(peak_temp_c: f64, peak_status: i32) -> &'static str {
    if peak_status >= 3 || peak_temp_c >= 45.0 {
        "Throttling"
    } else if peak_status == 2 || peak_temp_c >= 41.5 {
        "Hot"
    } else if peak_status == 1 || peak_temp_c >= 37.5 {
        "Warm"
    } else {
        "Cool"
    }
}

pub fn evaluate_drive_health(input: &DriveHealthSampleInput) -> DriveHealthReport {
    let duration_sec = if input.ended_at_ms > input.started_at_ms {
        ((input.ended_at_ms - input.started_at_ms) / 1_000) as u64
    } else {
        0
    };

    let total_frames = input.frames_sent.max(input.frames_encoded) + input.frames_dropped;
    let drop_rate_pct = if total_frames > 0 {
        round2((input.frames_dropped as f64) * 100.0 / (total_frames as f64))
    } else {
        0.0
    };

    let (avg_kbps, min_kbps, max_kbps, stability_pct) = bitrate_stats(&input.bitrate_samples_kbps);
    let avg_fps = mean_positive(&input.fps_samples);
    let headroom = thermal_headroom_label(input.peak_temp_c, input.peak_thermal_status);

    let mut score: f64 = 100.0;
    // Frame drops penalty (up to -35 pts)
    score -= (drop_rate_pct * 8.0).min(35.0);
    // Reconnect penalties
    score -= ((input.aa_reconnects as f64) * 10.0).min(30.0);
    score -= ((input.usb_reconnects as f64) * 14.0).min(35.0);
    // Bitrate instability penalty (only when we have active bitrate samples)
    if avg_kbps > 0.0 && stability_pct < 85.0 {
        score -= ((85.0 - stability_pct) * 0.4).min(15.0);
    }
    // Thermal headroom penalty
    score -= match headroom {
        "Throttling" => 18.0,
        "Hot" => 8.0,
        "Warm" => 2.0,
        _ => 0.0,
    };
    // Audio underruns penalty (up to -10 pts)
    if input.audio_underruns > 0 {
        score -= ((input.audio_underruns as f64) * 1.5).min(10.0);
    }

    let final_score = score.round().clamp(0.0, 100.0) as i32;
    let grade = match final_score {
        95..=100 => "A+",
        85..=94 => "A",
        70..=84 => "B",
        50..=69 => "C",
        _ => "D",
    };

    let tip = if input.usb_reconnects > 0 {
        format!(
            "{} USB reconnect(s) detected — inspect cable seat or enable CBR 4 Mbps in Advanced settings.",
            input.usb_reconnects
        )
    } else if headroom == "Throttling" || headroom == "Hot" {
        format!(
            "Phone peaked at {:.1}°C ({headroom}) — keep out of direct sun or try 720p downscale for cooler long drives.",
            input.peak_temp_c
        )
    } else if drop_rate_pct >= 1.0 {
        format!(
            "Dropped {} frames ({:.2}%) — try 30 fps or 4 Mbps CBR for zero-drop stability.",
            input.frames_dropped, drop_rate_pct
        )
    } else if input.aa_reconnects > 0 {
        format!(
            "{} Android Auto session recovery — enable Battery Unrestricted for AutoForge and Android Auto.",
            input.aa_reconnects
        )
    } else if avg_kbps > 0.0 && stability_pct < 75.0 {
        "Bitrate fluctuated significantly — switching H.264 High Profile OFF keeps CBR rock-steady."
            .to_string()
    } else if input.audio_underruns >= 3 {
        "Minor audio underruns detected — check Bluetooth interference or switch audio route."
            .to_string()
    } else {
        "Rock-solid drive — zero-hassle link, cool thermals, and clean frame pacing.".to_string()
    };

    DriveHealthReport {
        car_name: input.car_name.clone(),
        link_type: input.link_type.clone(),
        projection_mode: input.projection_mode.clone(),
        audio_mode: input.audio_mode.clone(),
        started_at_ms: input.started_at_ms,
        ended_at_ms: input.ended_at_ms,
        duration_sec,
        frames_encoded: input.frames_encoded,
        frames_sent: input.frames_sent,
        frames_dropped: input.frames_dropped,
        drop_rate_pct,
        keyframes_requested: input.keyframes_requested,
        aa_reconnects: input.aa_reconnects,
        usb_reconnects: input.usb_reconnects,
        audio_underruns: input.audio_underruns,
        avg_kbps,
        min_kbps,
        max_kbps,
        stability_pct,
        avg_fps,
        start_temp_c: round1(input.start_temp_c),
        peak_temp_c: round1(input.peak_temp_c),
        peak_thermal_status: input.peak_thermal_status,
        thermal_headroom: headroom.to_string(),
        score: final_score,
        grade: grade.to_string(),
        tip,
    }
}

pub fn format_duration(sec: u64) -> String {
    let h = sec / 3600;
    let m = (sec % 3600) / 60;
    let s = sec % 60;
    if h > 0 {
        format!("{h}h {m:02}m")
    } else if m > 0 {
        format!("{m}m {s:02}s")
    } else {
        format!("{s}s")
    }
}

pub fn format_shareable_report(r: &DriveHealthReport) -> String {
    format!(
        "AutoForge Drive Health Report — Grade {} ({}/100)\n\
Car: {} ({})\n\
Interface: {} | Audio: {}\n\
Uptime: {} | Avg FPS: {:.1}\n\
Frames: {} sent, {} dropped ({:.2}%)\n\
Bitrate: {:.0} kbps avg ({:.0}-{:.0} kbps, {:.0}% stability)\n\
Reconnects: {} AA, {} USB | Keyframes: {}\n\
Thermal: {:.1}°C -> {:.1}°C peak ({})\n\
Note: {}",
        r.grade,
        r.score,
        r.car_name,
        r.link_type,
        r.projection_mode,
        r.audio_mode,
        format_duration(r.duration_sec),
        r.avg_fps,
        r.frames_sent,
        r.frames_dropped,
        r.drop_rate_pct,
        r.avg_kbps,
        r.min_kbps,
        r.max_kbps,
        r.stability_pct,
        r.aa_reconnects,
        r.usb_reconnects,
        r.keyframes_requested,
        r.start_temp_c,
        r.peak_temp_c,
        r.thermal_headroom,
        r.tip
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base_input() -> DriveHealthSampleInput {
        DriveHealthSampleInput {
            car_name: "Geely Emgrand".into(),
            link_type: "USB Cable".into(),
            projection_mode: "Android Auto".into(),
            audio_mode: "Lossless 48kHz PCM".into(),
            started_at_ms: 1_700_000_000_000,
            ended_at_ms: 1_700_003_600_000, // 1h
            frames_encoded: 108_000,
            frames_sent: 108_000,
            frames_dropped: 0,
            keyframes_requested: 2,
            aa_reconnects: 0,
            usb_reconnects: 0,
            audio_underruns: 0,
            bitrate_samples_kbps: vec![3800.0, 3810.0, 3790.0, 3805.0, 3795.0],
            fps_samples: vec![30.0, 30.0, 29.9, 30.1],
            start_temp_c: 31.0,
            peak_temp_c: 35.4,
            peak_thermal_status: 0,
        }
    }

    #[test]
    fn perfect_marathon_drive_scores_a_plus() {
        let rep = evaluate_drive_health(&base_input());
        assert_eq!(rep.grade, "A+");
        assert_eq!(rep.score, 100);
        assert_eq!(rep.duration_sec, 3600);
        assert_eq!(rep.drop_rate_pct, 0.0);
        assert!(rep.stability_pct > 99.0);
        assert_eq!(rep.thermal_headroom, "Cool");
        assert!(format_shareable_report(&rep).contains("Grade A+ (100/100)"));
    }

    #[test]
    fn thermal_throttling_and_usb_resets_lower_grade_with_actionable_tip() {
        let mut inp = base_input();
        inp.usb_reconnects = 2;
        inp.frames_dropped = 450;
        inp.peak_temp_c = 46.2;
        inp.peak_thermal_status = 3;
        let rep = evaluate_drive_health(&inp);
        assert!(rep.score < 60);
        assert!(rep.grade == "C" || rep.grade == "D");
        assert_eq!(rep.thermal_headroom, "Throttling");
        assert!(rep.tip.contains("USB reconnect"));
    }

    #[test]
    fn empty_samples_never_produce_nan() {
        let mut inp = base_input();
        inp.frames_encoded = 0;
        inp.frames_sent = 0;
        inp.bitrate_samples_kbps.clear();
        inp.fps_samples.clear();
        let rep = evaluate_drive_health(&inp);
        assert!(rep.avg_kbps.is_finite());
        assert!(rep.stability_pct.is_finite());
        assert!(rep.drop_rate_pct.is_finite());
    }
}
