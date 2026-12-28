//! ELM327 / SAE J1979 OBD-II protocol command builder, PID decoder, and SAE J2012 DTC decoder.
//!
//! Pure, allocation-light, panic-free Rust parser designed for real-world Bluetooth Classic
//! ELM327 v1.5/v2.1 adapters (including multi-ECU CAN ISO 15765-4 frames, `SEARCHING...`
//! preambles, `BUS INIT:...OK` banners, spaces/no-spaces formatting, and ISO-TP multi-frame
//! `0:`/`1:`/`2:` DTC payloads).

use serde::{Deserialize, Serialize};

/// Recommended ELM327 initialization command sequence (sent with `\r`, waiting for `>`).
pub const ELM327_INIT_COMMANDS: [&str; 6] = ["ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0"];

/// Fast-poll PIDs queried every cycle (~4-5 Hz): RPM, Speed, MAP, Throttle, Engine Load.
pub const FAST_PIDS: [&str; 5] = ["010C", "010D", "010B", "0111", "0104"];

/// Slow-poll PIDs queried periodically (~1 Hz): Coolant, Baro, STFT, LTFT, Voltage, Intake, Fuel, Oil, MIL.
pub const SLOW_PIDS: [&str; 9] = [
    "0105", "0133", "0106", "0107", "0142", "010F", "012F", "015C", "0101",
];

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObdPidReading {
    pub pid: String,
    pub value: f64,
    pub unit: String,
    pub mil_on: Option<bool>,
    pub dtc_count: Option<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObdDtcEntry {
    pub code: String,
    pub category: String,
    pub description: String,
    pub pending: bool,
}

/// Computes gauge boost (positive) or intake vacuum (negative) in kPa from MAP and barometric pressure.
/// Falls back to standard sea-level atmospheric pressure (`101.325 kPa`) when barometric pressure is absent.
pub fn compute_boost_kpa(map_kpa: f64, baro_kpa: Option<f64>) -> f64 {
    let ref_baro = baro_kpa
        .filter(|&b| (50.0..=120.0).contains(&b))
        .unwrap_or(101.325);
    map_kpa - ref_baro
}

/// Converts kPa to PSI (`1 kPa = 0.1450377377 psi`).
pub fn kpa_to_psi(kpa: f64) -> f64 {
    kpa * 0.145_037_737_7
}

/// Parses ELM327 `ATRV` direct pin-16 battery voltage responses (e.g. `"14.2V"`, `"12.6V\r>"`, `"13.8"`).
pub fn parse_atrv_volts(raw: &str) -> Option<f64> {
    let mut num = String::new();
    for ch in raw.chars() {
        if ch.is_ascii_digit() || (ch == '.' && !num.contains('.')) {
            num.push(ch);
        } else if !num.is_empty() {
            break;
        }
    }
    let v = num.parse::<f64>().ok()?;
    if (4.0..=24.0).contains(&v) {
        Some((v * 100.0).round() / 100.0)
    } else {
        None
    }
}

/// Sanitizes an ELM327 Mode 01 response and extracts the first valid `[0x41, pid, data...]` payload.
fn extract_mode01_bytes(raw: &str, expected_pid: u8) -> Option<Vec<u8>> {
    let upper = raw.to_ascii_uppercase();
    if upper.contains("NO DATA")
        || upper.contains("UNABLE TO CONNECT")
        || upper.contains("BUS ERROR")
        || upper.contains("CAN ERROR")
        || upper.contains("STOPPED")
        || upper.contains("?")
    {
        return None;
    }

    for line in upper.lines() {
        let trimmed = line.trim().trim_matches('>');
        if trimmed.is_empty()
            || trimmed.starts_with("SEARCHING")
            || trimmed.starts_with("BUS INIT")
            || trimmed.starts_with("ELM")
            || trimmed.starts_with("AT")
        {
            continue;
        }
        // Strip optional ISO-TP frame index like "0:" if present.
        let body = trimmed
            .split_once(':')
            .map(|(_, rest)| rest)
            .unwrap_or(trimmed);
        let raw_hex: String = body.chars().filter(|c| c.is_ascii_hexdigit()).collect();
        // 11-bit CAN headers (e.g. "7E8" + "03410D50") have 3 hex nibbles, making total length odd.
        let hex_only = if (raw_hex.len() & 1) == 1 && raw_hex.len() >= 7 {
            &raw_hex[3..]
        } else {
            raw_hex.as_str()
        };
        if hex_only.len() < 4 || (hex_only.len() & 1) != 0 {
            continue;
        }
        let bytes = hex_to_bytes(hex_only)?;
        // Locate 0x41 <expected_pid> (handles optional 3-nibble/2-byte CAN header prefix too).
        if let Some(pos) = bytes
            .windows(2)
            .position(|w| w[0] == 0x41 && w[1] == expected_pid)
        {
            return Some(bytes[pos..].to_vec());
        }
    }
    None
}

fn hex_to_bytes(hex: &str) -> Option<Vec<u8>> {
    if (hex.len() & 1) != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(hex.len() / 2);
    let b = hex.as_bytes();
    for i in (0..b.len()).step_by(2) {
        let s = std::str::from_utf8(&b[i..i + 2]).ok()?;
        out.push(u8::from_str_radix(s, 16).ok()?);
    }
    Some(out)
}

/// Parses an ELM327 Mode 01 response for `pid_cmd` (e.g. `"010C"` or `"0C"`).
pub fn parse_mode01_response(pid_cmd: &str, raw: &str) -> Option<ObdPidReading> {
    let clean_cmd: String = pid_cmd
        .trim()
        .to_ascii_uppercase()
        .chars()
        .filter(|c| c.is_ascii_hexdigit())
        .collect();
    let pid_hex = if clean_cmd.len() == 4 && clean_cmd.starts_with("01") {
        &clean_cmd[2..4]
    } else if clean_cmd.len() == 2 {
        &clean_cmd[0..2]
    } else {
        return None;
    };
    let pid = u8::from_str_radix(pid_hex, 16).ok()?;
    let bytes = extract_mode01_bytes(raw, pid)?;
    let data = &bytes[2..];

    let pid_label = format!("01{pid:02X}");
    match pid {
        // 010C: Engine RPM = ((A*256)+B) / 4
        0x0C if data.len() >= 2 => {
            let rpm = ((data[0] as f64) * 256.0 + (data[1] as f64)) / 4.0;
            Some(ObdPidReading {
                pid: pid_label,
                value: rpm,
                unit: "rpm".into(),
                mil_on: None,
                dtc_count: None,
            })
        }
        // 010D: Vehicle Speed = A km/h
        0x0D if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: data[0] as f64,
            unit: "km/h".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0105: Coolant Temp = A - 40 °C
        0x05 if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: (data[0] as i32 - 40) as f64,
            unit: "°C".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 010B: Intake Manifold Absolute Pressure = A kPa
        0x0B if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: data[0] as f64,
            unit: "kPa".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0133: Barometric Pressure = A kPa
        0x33 if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: data[0] as f64,
            unit: "kPa".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0111: Throttle Position = A * 100 / 255 %
        0x11 if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: (data[0] as f64) * 100.0 / 255.0,
            unit: "%".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0104: Calculated Engine Load = A * 100 / 255 %
        0x04 if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: (data[0] as f64) * 100.0 / 255.0,
            unit: "%".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0106: Short-Term Fuel Trim Bank 1 = (A - 128) * 100 / 128 %
        0x06 if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: ((data[0] as f64) - 128.0) * 100.0 / 128.0,
            unit: "%".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0107: Long-Term Fuel Trim Bank 1 = (A - 128) * 100 / 128 %
        0x07 if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: ((data[0] as f64) - 128.0) * 100.0 / 128.0,
            unit: "%".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0142: Control Module Voltage = ((A*256)+B) / 1000 V
        0x42 if data.len() >= 2 => {
            let v = ((data[0] as f64) * 256.0 + (data[1] as f64)) / 1000.0;
            Some(ObdPidReading {
                pid: pid_label,
                value: v,
                unit: "V".into(),
                mil_on: None,
                dtc_count: None,
            })
        }
        // 010F: Intake Air Temp = A - 40 °C
        0x0F if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: (data[0] as i32 - 40) as f64,
            unit: "°C".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 012F: Fuel Tank Level Input = A * 100 / 255 %
        0x2F if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: (data[0] as f64) * 100.0 / 255.0,
            unit: "%".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 015C: Engine Oil Temp = A - 40 °C
        0x5C if !data.is_empty() => Some(ObdPidReading {
            pid: pid_label,
            value: (data[0] as i32 - 40) as f64,
            unit: "°C".into(),
            mil_on: None,
            dtc_count: None,
        }),
        // 0101: Monitor status since DTCs cleared (bit 7 = MIL on, bits 0..6 = DTC count)
        0x01 if !data.is_empty() => {
            let mil = (data[0] & 0x80) != 0;
            let count = data[0] & 0x7F;
            Some(ObdPidReading {
                pid: pid_label,
                value: count as f64,
                unit: "dtcs".into(),
                mil_on: Some(mil),
                dtc_count: Some(count),
            })
        }
        _ => None,
    }
}

/// Decodes Mode 03 (`pending = false`, reply header `0x43`) or Mode 07 (`pending = true`,
/// reply header `0x47`) SAE J2012 DTC lists, supporting both single-frame and ISO-TP CAN
/// multi-frame responses (`0: 43 ...`, `1: ...`).
pub fn parse_dtc_response(raw: &str, pending: bool) -> Vec<ObdDtcEntry> {
    let expected_hdr: u8 = if pending { 0x47 } else { 0x43 };
    let upper = raw.to_ascii_uppercase();
    if upper.contains("NO DATA") || upper.contains("UNABLE TO CONNECT") || upper.contains("?") {
        return Vec::new();
    }

    // Collect cleaned hex lines; check if ISO-TP multi-frame (`0:`, `1:`, ...) is used.
    let mut is_isotp = false;
    let mut isotp_stream = Vec::<u8>::new();
    let mut single_lines = Vec::<Vec<u8>>::new();

    for line in upper.lines() {
        let trimmed = line.trim().trim_matches('>');
        if trimmed.is_empty() || trimmed.starts_with("SEARCHING") || trimmed.starts_with("BUS INIT")
        {
            continue;
        }
        if let Some((prefix, rest)) = trimmed.split_once(':') {
            if prefix.len() == 1 && prefix.chars().all(|c| c.is_ascii_hexdigit()) {
                is_isotp = true;
                let hex: String = rest.chars().filter(|c| c.is_ascii_hexdigit()).collect();
                if let Some(mut chunk) = hex_to_bytes(&hex) {
                    isotp_stream.append(&mut chunk);
                }
                continue;
            }
        }
        // Skip standalone ISO-TP byte-count line like "00A" (3 hex digits = 10 bytes).
        let raw_hex: String = trimmed.chars().filter(|c| c.is_ascii_hexdigit()).collect();
        if raw_hex.len() == 3 {
            continue;
        }
        // Strip 3-nibble 11-bit CAN header (e.g. 7E8...) when total hex length is odd.
        let hex = if (raw_hex.len() & 1) == 1 && raw_hex.len() >= 5 {
            &raw_hex[3..]
        } else {
            raw_hex.as_str()
        };
        if hex.len() >= 2 && (hex.len() & 1) == 0 {
            if let Some(bytes) = hex_to_bytes(hex) {
                single_lines.push(bytes);
            }
        }
    }

    let mut payloads: Vec<Vec<u8>> = Vec::new();
    if is_isotp && !isotp_stream.is_empty() {
        if let Some(pos) = isotp_stream.iter().position(|&b| b == expected_hdr) {
            let after = &isotp_stream[pos + 1..];
            // In CAN ISO 15765-4 Mode 03/07, byte after 0x43/0x47 is the DTC count when
            // remaining length is odd (`1 + 2*N`) or matches `after[0] as usize * 2`.
            let dtc_bytes = strip_optional_can_count(after);
            payloads.push(dtc_bytes.to_vec());
        }
    } else {
        for bytes in single_lines {
            if let Some(pos) = bytes.iter().position(|&b| b == expected_hdr) {
                let after = &bytes[pos + 1..];
                payloads.push(strip_optional_can_count(after).to_vec());
            }
        }
    }

    let mut seen = std::collections::HashSet::<String>::new();
    let mut out = Vec::new();
    for buf in payloads {
        let mut idx = 0;
        while idx + 1 < buf.len() {
            let b0 = buf[idx];
            let b1 = buf[idx + 1];
            idx += 2;
            if b0 == 0x00 && b1 == 0x00 {
                continue;
            }
            let code = decode_j2012_code(b0, b1);
            if seen.insert(code.clone()) {
                let (cat, desc) = describe_dtc(&code);
                out.push(ObdDtcEntry {
                    code,
                    category: cat.to_string(),
                    description: desc.to_string(),
                    pending,
                });
            }
        }
    }
    out
}

fn strip_optional_can_count(after: &[u8]) -> &[u8] {
    if after.is_empty() {
        return after;
    }
    // ISO 15765-4 CAN replies include a 1-byte DTC count right after 0x43/0x47:
    // e.g. `43 02 01 33 04 20` (count=2, 5 bytes after 0x43) or `43 00` (count=0).
    // Legacy KWP/ISO-9141 replies omit the count and send 6 bytes (3 padded 2-byte slots).
    let count = after[0] as usize;
    if after.len() == 1 && count == 0 {
        return &[];
    }
    if (after.len() & 1) == 1 && count * 2 < after.len() {
        return &after[1..1 + count * 2];
    }
    if count > 0 && count * 2 == after.len() - 1 {
        return &after[1..];
    }
    after
}

/// Decodes a 2-byte SAE J2012 DTC into e.g. `"P0420"`, `"C0035"`, `"B1200"`, `"U0100"`.
pub fn decode_j2012_code(b0: u8, b1: u8) -> String {
    let prefix = match (b0 >> 6) & 0x03 {
        0 => 'P',
        1 => 'C',
        2 => 'B',
        _ => 'U',
    };
    let d1 = (b0 >> 4) & 0x03;
    let d2 = b0 & 0x0F;
    let d3 = (b1 >> 4) & 0x0F;
    let d4 = b1 & 0x0F;
    format!("{prefix}{d1:X}{d2:X}{d3:X}{d4:X}")
}

/// Validates an ELM327 Mode 04 clear-DTC response (`44`).
pub fn is_clear_dtc_ack(raw: &str) -> bool {
    let upper = raw.to_ascii_uppercase();
    if upper.contains("NO DATA") || upper.contains("ERROR") || upper.contains("?") {
        return false;
    }
    upper.lines().any(|line| {
        let hex: String = line.chars().filter(|c| c.is_ascii_hexdigit()).collect();
        hex == "44" || hex.ends_with("44") && hex.len() <= 8
    })
}

/// Plain-English category & description for common SAE J2012 diagnostic trouble codes.
pub fn describe_dtc(code: &str) -> (&'static str, &'static str) {
    let category = match code.as_bytes().first().copied() {
        Some(b'P') => "Powertrain",
        Some(b'C') => "Chassis",
        Some(b'B') => "Body",
        Some(b'U') => "Network / CAN",
        _ => "Unknown",
    };
    let desc = match code {
        "P0100" => "Mass or Volume Air Flow (MAF) Circuit Malfunction",
        "P0101" => "Mass Air Flow (MAF) Sensor Range / Performance",
        "P0102" => "Mass Air Flow (MAF) Sensor Circuit Low Input",
        "P0103" => "Mass Air Flow (MAF) Sensor Circuit High Input",
        "P0105" => "Manifold Absolute Pressure (MAP) Circuit Malfunction",
        "P0106" => "MAP / Barometric Pressure Circuit Range / Performance",
        "P0107" => "MAP Sensor Circuit Low Input",
        "P0108" => "MAP Sensor Circuit High Input",
        "P0110" => "Intake Air Temperature (IAT) Sensor Circuit Malfunction",
        "P0112" => "Intake Air Temperature Sensor Circuit Low",
        "P0113" => "Intake Air Temperature Sensor Circuit High",
        "P0115" => "Engine Coolant Temperature (ECT) Circuit Malfunction",
        "P0116" => "Engine Coolant Temperature Range / Performance",
        "P0117" => "Engine Coolant Temperature Circuit Low",
        "P0118" => "Engine Coolant Temperature Circuit High",
        "P0120" => "Throttle Position Sensor (TPS) Circuit Malfunction",
        "P0121" => "Throttle Position Sensor Range / Performance",
        "P0122" => "Throttle Position Sensor Circuit Low",
        "P0123" => "Throttle Position Sensor Circuit High",
        "P0128" => "Coolant Thermostat Below Regulating Temperature",
        "P0130" => "O2 Sensor Circuit Bank 1 Sensor 1",
        "P0131" => "O2 Sensor Circuit Low Voltage Bank 1 Sensor 1",
        "P0133" => "O2 Sensor Slow Response Bank 1 Sensor 1",
        "P0135" => "O2 Sensor Heater Circuit Bank 1 Sensor 1",
        "P0136" => "O2 Sensor Circuit Bank 1 Sensor 2",
        "P0141" => "O2 Sensor Heater Circuit Bank 1 Sensor 2",
        "P0171" => "System Too Lean (Bank 1)",
        "P0172" => "System Too Rich (Bank 1)",
        "P0174" => "System Too Lean (Bank 2)",
        "P0175" => "System Too Rich (Bank 2)",
        "P0190" => "Fuel Rail Pressure Sensor Circuit",
        "P0201" => "Injector Circuit Malfunction - Cylinder 1",
        "P0202" => "Injector Circuit Malfunction - Cylinder 2",
        "P0203" => "Injector Circuit Malfunction - Cylinder 3",
        "P0204" => "Injector Circuit Malfunction - Cylinder 4",
        "P0234" => "Turbocharger / Supercharger Overboost Condition",
        "P0299" => "Turbocharger / Supercharger Underboost Condition",
        "P0300" => "Random / Multiple Cylinder Misfire Detected",
        "P0301" => "Cylinder 1 Misfire Detected",
        "P0302" => "Cylinder 2 Misfire Detected",
        "P0303" => "Cylinder 3 Misfire Detected",
        "P0304" => "Cylinder 4 Misfire Detected",
        "P0325" => "Knock Sensor 1 Circuit Malfunction",
        "P0335" => "Crankshaft Position Sensor A Circuit",
        "P0340" => "Camshaft Position Sensor A Circuit",
        "P0400" => "Exhaust Gas Recirculation (EGR) Flow Malfunction",
        "P0401" => "EGR Insufficient Flow Detected",
        "P0420" => "Catalyst System Efficiency Below Threshold (Bank 1)",
        "P0430" => "Catalyst System Efficiency Below Threshold (Bank 2)",
        "P0440" => "Evaporative Emission Control System Malfunction",
        "P0442" => "EVAP System Small Leak Detected",
        "P0446" => "EVAP Vent Control Circuit Malfunction",
        "P0455" => "EVAP System Large Leak Detected",
        "P0456" => "EVAP System Very Small Leak Detected",
        "P0500" => "Vehicle Speed Sensor (VSS) Malfunction",
        "P0505" => "Idle Air Control System Malfunction",
        "P0506" => "Idle Control System RPM Lower Than Expected",
        "P0507" => "Idle Control System RPM Higher Than Expected",
        "P0562" => "System Voltage Low",
        "P0563" => "System Voltage High",
        "P0606" => "ECM / PCM Processor Fault",
        "P0700" => "Transmission Control System Malfunction",
        "P2135" => "Throttle / Pedal Position Sensor A/B Voltage Correlation",
        "P2187" => "System Too Lean at Idle (Bank 1)",
        "P2188" => "System Too Rich at Idle (Bank 1)",
        "C0035" => "Left Front Wheel Speed Sensor Circuit",
        "C0040" => "Right Front Wheel Speed Sensor Circuit",
        "U0100" => "Lost Communication With ECM / PCM",
        "U0101" => "Lost Communication With TCM (Transmission)",
        "U0121" => "Lost Communication With ABS Control Module",
        "U0140" => "Lost Communication With Body Control Module (BCM)",
        "U0155" => "Lost Communication With Instrument Panel Cluster",
        _ => "Manufacturer / Standard OBD-II Diagnostic Code",
    };
    (category, desc)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_core_mode01_pids_with_and_without_spaces() {
        // RPM: 0x1AF8 = 6904 -> 6904 / 4 = 1726.0 rpm
        let rpm = parse_mode01_response("010C", "SEARCHING...\r\n41 0C 1A F8 \r\n>").unwrap();
        assert!((rpm.value - 1726.0).abs() < 1e-6);
        assert_eq!(rpm.unit, "rpm");

        // Speed: 0x50 = 80 km/h (no spaces, with CAN header)
        let spd = parse_mode01_response("010D", "7E803410D50\r>").unwrap();
        assert!((spd.value - 80.0).abs() < 1e-6);

        // Coolant: 0x82 (130) - 40 = 90 °C
        let ect = parse_mode01_response("0105", "410582\r>").unwrap();
        assert!((ect.value - 90.0).abs() < 1e-6);

        // MAP 145 kPa (0x91) & Baro 100 kPa (0x64) -> +45 kPa (~6.53 psi boost)
        let map = parse_mode01_response("010B", "41 0B 91").unwrap();
        let baro = parse_mode01_response("0133", "41 33 64").unwrap();
        let boost = compute_boost_kpa(map.value, Some(baro.value));
        assert!((boost - 45.0).abs() < 1e-6);
        assert!((kpa_to_psi(boost) - 6.5267).abs() < 0.01);

        // STFT: 0x88 (136) -> (136-128)*100/128 = +6.25%
        let stft = parse_mode01_response("0106", "41 06 88").unwrap();
        assert!((stft.value - 6.25).abs() < 1e-6);

        // LTFT: 0x78 (120) -> -6.25%
        let ltft = parse_mode01_response("0107", "41 07 78").unwrap();
        assert!((ltft.value + 6.25).abs() < 1e-6);

        // Voltage: 0x3714 = 14100 -> 14.1 V
        let volt = parse_mode01_response("0142", "41 42 37 14").unwrap();
        assert!((volt.value - 14.1).abs() < 1e-6);

        // MIL + 3 DTCs: 0x83 = bit7 + 3
        let mil = parse_mode01_response("0101", "41 01 83 07 65 04").unwrap();
        assert_eq!(mil.mil_on, Some(true));
        assert_eq!(mil.dtc_count, Some(3));
    }

    #[test]
    fn parses_atrv_and_rejects_no_data() {
        assert_eq!(parse_atrv_volts("14.2V\r\n>"), Some(14.2));
        assert_eq!(parse_atrv_volts("12.55V"), Some(12.55));
        assert_eq!(parse_atrv_volts("NO DATA"), None);
        assert!(parse_mode01_response("010C", "NO DATA\r>").is_none());
        assert!(parse_mode01_response("010C", "UNABLE TO CONNECT\r>").is_none());
    }

    #[test]
    fn decodes_single_and_isotp_multiframe_dtcs() {
        // Single-frame CAN: 43 <count=2> P0133 (0133) P0420 (0420)
        let dtcs = parse_dtc_response("43 02 01 33 04 20\r>", false);
        assert_eq!(dtcs.len(), 2);
        assert_eq!(dtcs[0].code, "P0133");
        assert_eq!(dtcs[1].code, "P0420");
        assert!(dtcs[1].description.contains("Catalyst"));

        // ISO-TP multi-frame CAN pending DTCs (0x47): count=4 -> P0300, C0035, B1200, U0100
        let raw_iso = "00A\r\n0: 47 04 03 00 40 35\r\n1: 92 00 C1 00 00 00\r\n>";
        let pending = parse_dtc_response(raw_iso, true);
        let codes: Vec<&str> = pending.iter().map(|d| d.code.as_str()).collect();
        assert_eq!(codes, vec!["P0300", "C0035", "B1200", "U0100"]);
        assert!(pending.iter().all(|d| d.pending));
        assert_eq!(pending[3].category, "Network / CAN");

        // Zero DTCs
        assert!(parse_dtc_response("43 00\r>", false).is_empty());
        assert!(parse_dtc_response("43 00 00 00 00 00 00\r>", false).is_empty());
    }

    #[test]
    fn validates_mode04_clear_ack() {
        assert!(is_clear_dtc_ack("44\r\n>"));
        assert!(is_clear_dtc_ack("7E8 01 44\r>"));
        assert!(!is_clear_dtc_ack("NO DATA\r>"));
        assert!(!is_clear_dtc_ack("?"));
    }
}
