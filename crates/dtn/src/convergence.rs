//! Convergence-layer abstraction.
//!
//! The routing engine should not care whether a bundle leaves the device over
//! BLE GATT, Wi-Fi Direct, a LoRa bridge or an HTTPS gateway. This module defines
//! the capability contract and a registry that picks a layer for a bundle. The
//! concrete BLE implementation lives in Kotlin; the other adapters are declared
//! here so the boundary is real rather than aspirational.

/// Physical/logical transport family.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum LinkKind {
    Ble = 0,
    WifiDirect = 1,
    HttpGateway = 2,
    Loopback = 3,
}

impl LinkKind {
    pub const fn code(self) -> u8 {
        self as u8
    }

    pub fn from_code(code: u8) -> Option<Self> {
        match code {
            0 => Some(Self::Ble),
            1 => Some(Self::WifiDirect),
            2 => Some(Self::HttpGateway),
            3 => Some(Self::Loopback),
            _ => None,
        }
    }

    pub const fn label(self) -> &'static str {
        match self {
            Self::Ble => "BLE",
            Self::WifiDirect => "WI-FI DIRECT",
            Self::HttpGateway => "HTTP GATEWAY",
            Self::Loopback => "LOOPBACK",
        }
    }
}

/// What a convergence layer can carry.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LinkCapabilities {
    pub kind: LinkKind,
    /// Largest frame the layer accepts before fragmentation.
    pub mtu: u16,
    pub reliable: bool,
    /// Metered links are deprioritised for bulk traffic.
    pub metered: bool,
    pub frames_per_minute: u32,
}

pub trait ConvergenceLayer: Send {
    fn kind(&self) -> LinkKind;
    fn capabilities(&self) -> LinkCapabilities;
    fn available(&self) -> bool;
    /// Enable/disable a layer at runtime. Loopback ignores this.
    fn set_available(&mut self, available: bool) {
        let _ = available;
    }
}

/// BLE is always present on a phone and is the default DTN link.
pub struct BleLayer {
    pub available: bool,
}

impl Default for BleLayer {
    fn default() -> Self {
        Self { available: true }
    }
}

impl ConvergenceLayer for BleLayer {
    fn kind(&self) -> LinkKind {
        LinkKind::Ble
    }

    fn capabilities(&self) -> LinkCapabilities {
        LinkCapabilities {
            kind: LinkKind::Ble,
            mtu: 512,
            reliable: true,
            metered: false,
            frames_per_minute: 240,
        }
    }

    fn available(&self) -> bool {
        self.available
    }

    fn set_available(&mut self, available: bool) {
        self.available = available;
    }
}

/// Wi-Fi Direct offers a much larger MTU when both peers support it.
pub struct WifiDirectLayer {
    pub available: bool,
}

impl Default for WifiDirectLayer {
    fn default() -> Self {
        Self { available: false }
    }
}

impl ConvergenceLayer for WifiDirectLayer {
    fn kind(&self) -> LinkKind {
        LinkKind::WifiDirect
    }

    fn capabilities(&self) -> LinkCapabilities {
        LinkCapabilities {
            kind: LinkKind::WifiDirect,
            mtu: 16_384,
            reliable: true,
            metered: false,
            frames_per_minute: 600,
        }
    }

    fn available(&self) -> bool {
        self.available
    }

    fn set_available(&mut self, available: bool) {
        self.available = available;
    }
}

/// An occasional Internet uplink. Metered and high-latency, but it can move a
/// bundle across a city when no peer is nearby.
pub struct HttpGatewayLayer {
    pub available: bool,
}

impl Default for HttpGatewayLayer {
    fn default() -> Self {
        Self { available: false }
    }
}

impl ConvergenceLayer for HttpGatewayLayer {
    fn kind(&self) -> LinkKind {
        LinkKind::HttpGateway
    }

    fn capabilities(&self) -> LinkCapabilities {
        LinkCapabilities {
            kind: LinkKind::HttpGateway,
            mtu: 65_535,
            reliable: true,
            metered: true,
            frames_per_minute: 60,
        }
    }

    fn available(&self) -> bool {
        self.available
    }

    fn set_available(&mut self, available: bool) {
        self.available = available;
    }
}

/// In-process transport used by the simulator and tests.
pub struct LoopbackLayer;

impl ConvergenceLayer for LoopbackLayer {
    fn kind(&self) -> LinkKind {
        LinkKind::Loopback
    }

    fn capabilities(&self) -> LinkCapabilities {
        LinkCapabilities {
            kind: LinkKind::Loopback,
            mtu: 65_535,
            reliable: true,
            metered: false,
            frames_per_minute: u32::MAX,
        }
    }

    fn available(&self) -> bool {
        true
    }
}

/// Registry of convergence layers with deterministic selection.
pub struct ConvergenceManager {
    layers: Vec<Box<dyn ConvergenceLayer>>,
}

impl Default for ConvergenceManager {
    fn default() -> Self {
        Self::with_ble()
    }
}

impl ConvergenceManager {
    pub fn with_ble() -> Self {
        Self {
            layers: vec![Box::new(BleLayer::default())],
        }
    }

    pub fn register(&mut self, layer: Box<dyn ConvergenceLayer>) {
        self.layers
            .retain(|existing| existing.kind() != layer.kind());
        self.layers.push(layer);
    }

    pub fn set_available(&mut self, kind: LinkKind, available: bool) {
        for layer in &mut self.layers {
            if layer.kind() == kind {
                layer.set_available(available);
            }
        }
    }

    pub fn available(&self) -> Vec<LinkCapabilities> {
        self.layers
            .iter()
            .filter(|layer| layer.available())
            .map(|layer| layer.capabilities())
            .collect()
    }

    /// Pick the best available layer for a frame of `size` bytes. Unmetered
    /// layers win ties; larger MTUs win when a frame needs fewer fragments.
    pub fn best_for(&self, size: usize, allow_metered: bool) -> Option<LinkCapabilities> {
        let mut candidates: Vec<LinkCapabilities> = self
            .layers
            .iter()
            .filter(|layer| layer.available())
            .map(|layer| layer.capabilities())
            .filter(|caps| allow_metered || !caps.metered)
            .collect();
        candidates.sort_by_key(|caps| {
            let fits = caps.mtu as usize >= size;
            let metered_penalty = if caps.metered { 1 } else { 0 };
            // Lower tuple sorts first: unmetered, fits, higher mtu, higher rate.
            (
                metered_penalty,
                if fits { 0 } else { 1 },
                -(caps.mtu as i32),
                -(caps.frames_per_minute.min(1_000) as i32),
            )
        });
        candidates.into_iter().next()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_manager_has_ble() {
        let manager = ConvergenceManager::default();
        let available = manager.available();
        assert_eq!(available.len(), 1);
        assert_eq!(available[0].kind, LinkKind::Ble);
    }

    #[test]
    fn best_for_prefers_unmetered_and_fitting() {
        let mut manager = ConvergenceManager::default();
        manager.register(Box::new(WifiDirectLayer { available: true }));
        manager.register(Box::new(HttpGatewayLayer { available: true }));

        let small = manager.best_for(100, false).unwrap();
        assert_eq!(small.kind, LinkKind::WifiDirect, "unmetered large MTU wins");
        assert!(!small.metered);

        let metered = manager.best_for(100, true).unwrap();
        assert_eq!(metered.kind, LinkKind::WifiDirect);

        // With Wi-Fi unavailable, BLE is chosen over the metered gateway.
        manager.set_available(LinkKind::WifiDirect, false);
        let fallback = manager.best_for(100, false).unwrap();
        assert_eq!(fallback.kind, LinkKind::Ble);
    }

    #[test]
    fn link_codes_roundtrip() {
        for kind in [
            LinkKind::Ble,
            LinkKind::WifiDirect,
            LinkKind::HttpGateway,
            LinkKind::Loopback,
        ] {
            assert_eq!(LinkKind::from_code(kind.code()), Some(kind));
        }
        assert_eq!(LinkKind::from_code(9), None);
    }
}
