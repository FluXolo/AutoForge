//! Link policy rules & reconnect backoff (`UsbLinkForegroundService.companion`).

use crate::connection_state::{CarLink, ConnectionPhase, ConnectionSnapshot, WirelessPhase};

pub const MAX_CARBIT_RECONNECT_ATTEMPTS: i32 = 4;
pub const MAX_QD_ABSENT_ACCESSORY_ATTEMPTS: i32 = 5;
pub const QD_RECONNECT_DELAYS_MS: [i64; 5] = [1_500, 3_000, 5_000, 10_000, 15_000];

pub fn should_stop_on_error(previous: ConnectionPhase, snapshot: &ConnectionSnapshot) -> bool {
    snapshot.phase == ConnectionPhase::Error
        && previous != ConnectionPhase::Error
        && snapshot.link != CarLink::Wireless
}

pub fn after_failed_attempt(reconnect_until: i64, now: i64) -> Option<WirelessPhase> {
    if now < reconnect_until {
        None
    } else {
        Some(WirelessPhase::Failed)
    }
}

pub fn is_transport_io_failure(reason: &str) -> bool {
    let lower = reason.to_ascii_lowercase();
    lower.contains("read failed") || lower.contains("write failed") || lower.starts_with("watchdog")
}

pub fn qd_reconnect_delay_ms(attempt_1_based: usize) -> i64 {
    let idx = attempt_1_based
        .saturating_sub(1)
        .min(QD_RECONNECT_DELAYS_MS.len() - 1);
    QD_RECONNECT_DELAYS_MS[idx]
}

/// Pure policy: stop retrying QDLink once the USB accessory has been physically absent
/// for `MAX_QD_ABSENT_ACCESSORY_ATTEMPTS` consecutive checks (~30 s bounce grace),
/// preventing infinite unplugged battery/wakelock loops while keeping unlimited retries
/// whenever the car USB cable is actually still attached.
pub fn qd_absent_accessory_should_stop(consecutive_absent: i32) -> bool {
    consecutive_absent >= MAX_QD_ABSENT_ACCESSORY_ATTEMPTS
}

pub fn carbit_reconnect_delay_ms(attempt_1_based: i32) -> Option<i64> {
    if attempt_1_based <= 0 || attempt_1_based > MAX_CARBIT_RECONNECT_ATTEMPTS {
        return None;
    }
    Some(2_000i64 << (attempt_1_based - 1))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stops_only_on_the_change_into_error() {
        let error = ConnectionSnapshot {
            phase: ConnectionPhase::Error,
            ..Default::default()
        };
        assert!(should_stop_on_error(ConnectionPhase::Streaming, &error));
        assert!(!should_stop_on_error(
            ConnectionPhase::Error,
            &ConnectionSnapshot {
                link: CarLink::Cable,
                ..error.clone()
            }
        ));
        assert!(!should_stop_on_error(
            ConnectionPhase::Streaming,
            &ConnectionSnapshot {
                link: CarLink::Wireless,
                ..error
            }
        ));
        assert!(!should_stop_on_error(
            ConnectionPhase::Attached,
            &ConnectionSnapshot {
                phase: ConnectionPhase::Streaming,
                ..Default::default()
            }
        ));
    }

    #[test]
    fn failed_attempts_keep_trying_inside_reconnect_window() {
        assert_eq!(None, after_failed_attempt(120_000, 60_000));
        assert_eq!(
            Some(WirelessPhase::Failed),
            after_failed_attempt(120_000, 120_001)
        );
        assert_eq!(Some(WirelessPhase::Failed), after_failed_attempt(0, 5_000));
    }

    #[test]
    fn io_failure_and_backoff_schedules() {
        assert!(is_transport_io_failure("Read Failed: EIO"));
        assert!(is_transport_io_failure("write failed: pipe"));
        assert!(is_transport_io_failure("watchdog: silent"));
        assert!(!is_transport_io_failure("stopped by user"));

        assert_eq!(1_500, qd_reconnect_delay_ms(1));
        assert_eq!(3_000, qd_reconnect_delay_ms(2));
        assert_eq!(5_000, qd_reconnect_delay_ms(3));
        assert_eq!(10_000, qd_reconnect_delay_ms(4));
        assert_eq!(15_000, qd_reconnect_delay_ms(5));
        assert_eq!(15_000, qd_reconnect_delay_ms(99));

        assert_eq!(Some(2_000), carbit_reconnect_delay_ms(1));
        assert_eq!(Some(4_000), carbit_reconnect_delay_ms(2));
        assert_eq!(Some(8_000), carbit_reconnect_delay_ms(3));
        assert_eq!(Some(16_000), carbit_reconnect_delay_ms(4));
        assert_eq!(None, carbit_reconnect_delay_ms(5));
    }

    #[test]
    fn qd_absent_accessory_stops_after_grace_attempts() {
        assert!(!qd_absent_accessory_should_stop(0));
        assert!(!qd_absent_accessory_should_stop(1));
        assert!(!qd_absent_accessory_should_stop(4));
        assert!(qd_absent_accessory_should_stop(5));
        assert!(qd_absent_accessory_should_stop(20));
    }
}
