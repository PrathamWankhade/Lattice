//! Adaptive duty cycling.
//!
//! BLE scanning is the dominant battery cost in a DTN node. The plan returned
//! here is a pure function of battery, charging state, peer density, movement
//! and an explicit emergency override, so the same inputs always produce the
//! same radio schedule and the behaviour is testable without a radio.

/// Operating mode surfaced in the UI and used by the Android radio loop.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum PowerMode {
    /// Sparse scanning, long advertise interval. Preserves battery.
    Eco = 0,
    /// Default: responsive but not continuous.
    Balanced = 1,
    /// Emergency: scan aggressively even at low battery.
    EmergencyBoost = 2,
}

impl PowerMode {
    pub const fn code(self) -> u8 {
        self as u8
    }

    pub fn from_code(code: u8) -> Self {
        match code {
            0 => Self::Eco,
            2 => Self::EmergencyBoost,
            _ => Self::Balanced,
        }
    }

    pub const fn label(self) -> &'static str {
        match self {
            Self::Eco => "ECO",
            Self::Balanced => "BALANCED",
            Self::EmergencyBoost => "EMERGENCY BOOST",
        }
    }
}

/// Inputs gathered by the Android layer. All times are milliseconds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DutyInput {
    pub battery_pct: u8,
    pub charging: bool,
    pub peer_density: u32,
    pub moving: bool,
    pub emergency: bool,
}

impl Default for DutyInput {
    fn default() -> Self {
        Self {
            battery_pct: 100,
            charging: false,
            peer_density: 0,
            moving: false,
            emergency: false,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DutyPlan {
    pub mode: PowerMode,
    pub scan_window_ms: u32,
    pub scan_interval_ms: u32,
    pub advertise_interval_ms: u32,
    pub connect_window_ms: u32,
    pub reason: &'static str,
}

/// Pick a radio schedule. Emergency always wins; charging allows the most
/// responsive plan; low battery without charging degrades to eco even if the
/// node is moving.
pub fn plan(input: DutyInput) -> DutyPlan {
    let battery = input.battery_pct.min(100);

    if input.emergency {
        return DutyPlan {
            mode: PowerMode::EmergencyBoost,
            scan_window_ms: 8_000,
            scan_interval_ms: 10_000,
            advertise_interval_ms: 1_000,
            connect_window_ms: 15_000,
            reason: "emergency override",
        };
    }

    if input.charging {
        return DutyPlan {
            mode: PowerMode::Balanced,
            scan_window_ms: 6_000,
            scan_interval_ms: 15_000,
            advertise_interval_ms: 2_000,
            connect_window_ms: 10_000,
            reason: "charging",
        };
    }

    if battery < 15 {
        return DutyPlan {
            mode: PowerMode::Eco,
            scan_window_ms: 2_000,
            scan_interval_ms: 120_000,
            advertise_interval_ms: 15_000,
            connect_window_ms: 4_000,
            reason: "battery critical",
        };
    }

    if input.peer_density > 8 {
        return DutyPlan {
            mode: PowerMode::Eco,
            scan_window_ms: 3_000,
            scan_interval_ms: 60_000,
            advertise_interval_ms: 8_000,
            connect_window_ms: 6_000,
            reason: "dense mesh — reduce contention",
        };
    }

    if input.moving || input.peer_density == 0 {
        return DutyPlan {
            mode: PowerMode::Balanced,
            scan_window_ms: 5_000,
            scan_interval_ms: 20_000,
            advertise_interval_ms: 3_000,
            connect_window_ms: 8_000,
            reason: if input.moving {
                "moving — seek peers"
            } else {
                "no peers nearby"
            },
        };
    }

    DutyPlan {
        mode: PowerMode::Balanced,
        scan_window_ms: 4_000,
        scan_interval_ms: 30_000,
        advertise_interval_ms: 5_000,
        connect_window_ms: 6_000,
        reason: "stable neighbourhood",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn emergency_overrides_low_battery() {
        let plan = plan(DutyInput {
            battery_pct: 3,
            emergency: true,
            ..DutyInput::default()
        });
        assert_eq!(plan.mode, PowerMode::EmergencyBoost);
        assert!(plan.scan_window_ms >= 8_000);
    }

    #[test]
    fn critical_battery_goes_eco() {
        let plan = plan(DutyInput {
            battery_pct: 10,
            moving: true,
            ..DutyInput::default()
        });
        assert_eq!(plan.mode, PowerMode::Eco);
        assert!(plan.scan_interval_ms >= 60_000);
    }

    #[test]
    fn dense_mesh_reduces_scanning() {
        let plan = plan(DutyInput {
            battery_pct: 80,
            peer_density: 20,
            ..DutyInput::default()
        });
        assert_eq!(plan.mode, PowerMode::Eco);
        assert!(plan.reason.contains("dense"));
    }

    #[test]
    fn charging_is_responsive() {
        let plan = plan(DutyInput {
            battery_pct: 50,
            charging: true,
            ..DutyInput::default()
        });
        assert_eq!(plan.mode, PowerMode::Balanced);
        assert_eq!(plan.reason, "charging");
    }

    #[test]
    fn mode_codes_roundtrip() {
        for mode in [
            PowerMode::Eco,
            PowerMode::Balanced,
            PowerMode::EmergencyBoost,
        ] {
            assert_eq!(PowerMode::from_code(mode.code()), mode);
        }
    }
}
