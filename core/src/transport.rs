//! Transport abstraction: the same length-prefixed Noise session runs over
//! TCP (Wi-Fi, USB via adb reverse / tethering) and over a Bluetooth
//! Classic RFCOMM/SPP stream.

use crate::error::Result;
use crate::settings::ConnectionKind;
use std::collections::VecDeque;
use std::io::{self, Read, Write};
use std::net::{IpAddr, TcpStream};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

pub trait TransportStream: Read + Write + Send {
    /// Shut the stream down both ways; the peer sees EOF.
    fn shutdown(&self);
    fn set_read_timeout(&self, _timeout: Option<Duration>) -> Result<()> {
        Ok(())
    }
    fn set_write_timeout(&self, _timeout: Option<Duration>) -> Result<()> {
        Ok(())
    }
    /// Another handle to the same stream (socket clone semantics: shutting
    /// down any handle shuts down the stream).
    fn try_clone_box(&self) -> Result<Box<dyn TransportStream>>;
    /// Peer IP for TCP transports; None for Bluetooth / in-memory.
    fn peer_ip(&self) -> Option<IpAddr> {
        None
    }
}

impl TransportStream for TcpStream {
    fn shutdown(&self) {
        let _ = TcpStream::shutdown(self, std::net::Shutdown::Both);
    }
    fn set_read_timeout(&self, timeout: Option<Duration>) -> Result<()> {
        TcpStream::set_read_timeout(self, timeout)?;
        Ok(())
    }
    fn set_write_timeout(&self, timeout: Option<Duration>) -> Result<()> {
        TcpStream::set_write_timeout(self, timeout)?;
        Ok(())
    }
    fn try_clone_box(&self) -> Result<Box<dyn TransportStream>> {
        Ok(Box::new(self.try_clone()?))
    }
    fn peer_ip(&self) -> Option<IpAddr> {
        self.peer_addr().ok().map(|a| a.ip())
    }
}

/// Which physical path a stream arrived on, before labelling.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StreamKind {
    Tcp,
    Bluetooth,
}

/// Android USB tethering puts the phone at 192.168.42.129 and hands the PC an
/// address in 192.168.42.0/24.
pub fn is_usb_tethering_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            o[0] == 192 && o[1] == 168 && o[2] == 42
        }
        IpAddr::V6(_) => false,
    }
}

/// A loopback peer on the desktop listener is the local adb server
/// forwarding the phone's `adb reverse` connection (or a local process;
/// either way the Noise pairing check still gates the session, this only
/// labels it).
pub fn is_loopback_ip(ip: IpAddr) -> bool {
    ip.is_loopback()
}

/// Resolve the label shown in the connection pill for one session.
pub fn classify(kind: StreamKind, peer_ip: Option<IpAddr>, claim: Option<&str>) -> ConnectionKind {
    match kind {
        StreamKind::Bluetooth => ConnectionKind::Bluetooth,
        StreamKind::Tcp => {
            // USB only when BOTH signals agree: the user explicitly picked
            // the USB path AND the peer arrived over a USB-only route:
            // the tethering subnet, or loopback via `adb reverse`. A LAN
            // peer claiming USB is never labelled USB.
            let usb_route = peer_ip
                .map(|ip| is_usb_tethering_ip(ip) || is_loopback_ip(ip))
                .unwrap_or(false);
            if claim == Some("usb") && usb_route {
                ConnectionKind::Usb
            } else {
                ConnectionKind::Wifi
            }
        }
    }
}

impl ConnectionKind {
    pub fn as_str(&self) -> &'static str {
        match self {
            ConnectionKind::Wifi => "wifi",
            ConnectionKind::Usb => "usb",
            ConnectionKind::Bluetooth => "bluetooth",
        }
    }
    /// Pill order everywhere: WiFi, Bluetooth, USB. This is deliberately not
    /// the connection-priority order.
    pub const PILL_ORDER: [ConnectionKind; 3] = [
        ConnectionKind::Wifi,
        ConnectionKind::Bluetooth,
        ConnectionKind::Usb,
    ];
}

// Bluetooth RFCOMM bind spec + availability

/// Winsock `BT_PORT_ANY`: bind a dynamic RFCOMM channel.
pub const BT_PORT_ANY: u32 = 0xFFFF_FFFF;

/// Address parameters for one SOCKADDR_BTH, in platform-neutral form so the
/// bind/connect contract is unit-testable off Windows.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BluetoothAddrSpec {
    /// True = GUID_NULL, false = the Tele Dock SPP service UUID.
    pub service_class_id_is_null: bool,
    pub port: u32,
}

/// Server bind: GUID_NULL + BT_PORT_ANY (dynamic channel).
pub fn bluetooth_bind_spec() -> BluetoothAddrSpec {
    BluetoothAddrSpec {
        service_class_id_is_null: true,
        port: BT_PORT_ANY,
    }
}

/// Client connect: by service UUID (port 0, stack resolves the channel via
/// SDP) or by explicit channel (GUID_NULL + channel).
pub fn bluetooth_connect_spec(channel: u32) -> BluetoothAddrSpec {
    if channel == 0 {
        BluetoothAddrSpec {
            service_class_id_is_null: false,
            port: 0,
        }
    } else {
        BluetoothAddrSpec {
            service_class_id_is_null: true,
            port: channel,
        }
    }
}

/// RFCOMM channels are 1..=30; anything else from getsockname means the bind
/// did not really assign a channel.
pub fn valid_rfcomm_channel(channel: u32) -> bool {
    (1..=30).contains(&channel)
}

/// Address parameters for the SDP registration record.
///
/// This must be the address the listening socket is actually bound to,
/// exactly as `getsockname` returned it: the local radio address in
/// `bt_addr`, GUID_NULL, and the assigned RFCOMM channel. Microsoft's
/// WSAQUERYSET-for-Set-Service contract says `lpcsaBuffer` points to "the
/// SOCKADDR_BTH where the server is listening", obtained via getsockname.
/// Registering a fabricated address (bt_addr 0, service UUID in the
/// sockaddr) makes WSASetService reject the record on real Windows
/// stacks, which surfaced as "Bluetooth is not available on this PC" on a
/// PC whose radio was present and on. The service UUID belongs only in
/// WSAQUERYSET.lpServiceClassId, never in the local sockaddr.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BluetoothSdpAddrSpec {
    pub bt_addr: u64,
    pub service_class_id_is_null: bool,
    pub port: u32,
}

pub fn bluetooth_sdp_addr_spec(bound_bt_addr: u64, bound_channel: u32) -> BluetoothSdpAddrSpec {
    BluetoothSdpAddrSpec {
        bt_addr: bound_bt_addr,
        service_class_id_is_null: true,
        port: bound_channel,
    }
}

/// One Bluetooth device as Windows reports it (known/remembered/connected
/// or found by inquiry). Platform-neutral so list shaping is testable off
/// Windows; the Windows enumeration fills this in.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct BluetoothDeviceInfo {
    pub name: String,
    /// "AA:BB:CC:DD:EE:FF" form.
    pub address: String,
    pub connected: bool,
    /// Bonded/authenticated with this PC.
    pub authenticated: bool,
    pub remembered: bool,
}

/// Dedupe by address (inquiry can repeat a known device; the record with
/// the most state wins) and order connected, then authenticated, then
/// remembered, then name, so the phone the user is looking for is first.
pub fn merge_bluetooth_devices(devices: Vec<BluetoothDeviceInfo>) -> Vec<BluetoothDeviceInfo> {
    let mut by_address: Vec<BluetoothDeviceInfo> = Vec::new();
    for device in devices {
        let key = device.address.to_ascii_uppercase();
        if let Some(existing) = by_address
            .iter_mut()
            .find(|d| d.address.to_ascii_uppercase() == key)
        {
            existing.connected |= device.connected;
            existing.authenticated |= device.authenticated;
            existing.remembered |= device.remembered;
            if existing.name.trim().is_empty() && !device.name.trim().is_empty() {
                existing.name = device.name;
            }
        } else {
            by_address.push(device);
        }
    }
    by_address.sort_by(|a, b| {
        b.connected
            .cmp(&a.connected)
            .then(b.authenticated.cmp(&a.authenticated))
            .then(b.remembered.cmp(&a.remembered))
            .then(a.name.to_lowercase().cmp(&b.name.to_lowercase()))
            .then(a.address.cmp(&b.address))
    });
    by_address
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum BluetoothState {
    Unavailable,
    Binding,
    Available,
}

/// Bluetooth listener availability. `Available` is reached only after bind +
/// SDP registration succeed; a failed attempt returns to `Unavailable` so
/// opening the pairing tab can retry.
#[derive(Debug, Clone, Default)]
pub struct BluetoothAvailability {
    state: Arc<(Mutex<BluetoothState>, Condvar)>,
    /// Why the last bind attempt failed (WSA error text). Kept so the UI
    /// can say more than "not available" and debug mode can show it;
    /// cleared on the next successful bind.
    last_error: Arc<Mutex<Option<String>>>,
}

impl Default for BluetoothState {
    fn default() -> Self {
        BluetoothState::Unavailable
    }
}

impl BluetoothAvailability {
    pub fn new() -> Self {
        Self::default()
    }

    fn set(&self, next: BluetoothState) {
        let (lock, cvar) = &*self.state;
        *lock.lock().unwrap() = next;
        cvar.notify_all();
    }

    /// Start a bind attempt. False when already binding/available.
    pub fn begin_attempt(&self) -> bool {
        let (lock, _) = &*self.state;
        let mut state = lock.lock().unwrap();
        if *state == BluetoothState::Unavailable {
            *state = BluetoothState::Binding;
            true
        } else {
            false
        }
    }

    /// Bind + SDP registration succeeded: only now available.
    pub fn mark_available(&self) {
        *self.last_error.lock().unwrap() = None;
        self.set(BluetoothState::Available);
    }

    /// Bind failed: unavailable, and a later retry may begin.
    pub fn mark_failed(&self) {
        self.set(BluetoothState::Unavailable);
    }

    /// Bind failed with a reason worth showing (radio off, SDP rejected,
    /// ...). The reason survives until a bind succeeds.
    pub fn mark_failed_with(&self, reason: String) {
        *self.last_error.lock().unwrap() = Some(reason);
        self.set(BluetoothState::Unavailable);
    }

    pub fn last_error(&self) -> Option<String> {
        self.last_error.lock().unwrap().clone()
    }

    /// The accept loop died (listener no longer accepting): stop claiming
    /// availability, and let a later retry rebind.
    pub fn mark_listener_dead(&self) {
        let (lock, cvar) = &*self.state;
        let mut state = lock.lock().unwrap();
        if *state == BluetoothState::Available {
            *state = BluetoothState::Unavailable;
            cvar.notify_all();
        }
    }

    pub fn is_available(&self) -> bool {
        *self.state.0.lock().unwrap() == BluetoothState::Available
    }

    pub fn is_binding(&self) -> bool {
        *self.state.0.lock().unwrap() == BluetoothState::Binding
    }

    /// Wait until an in-flight bind attempt settles (available or failed), up
    /// to `timeout`.
    pub fn wait_settled(&self, timeout: Duration) -> bool {
        let (lock, cvar) = &*self.state;
        let deadline = std::time::Instant::now() + timeout;
        let mut state = lock.lock().unwrap();
        while *state == BluetoothState::Binding {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                break;
            }
            let (next, _) = cvar.wait_timeout(state, remaining).unwrap();
            state = next;
        }
        *state == BluetoothState::Available
    }
}

/// Consecutive accept-error counter for the Bluetooth accept loop: one
/// transient error must not kill the listener, but a run of them means the
/// listener is dead (Bluetooth turned off.
#[derive(Debug, Clone)]
pub struct AcceptFailureTracker {
    max_consecutive: u32,
    consecutive: u32,
}

impl AcceptFailureTracker {
    pub fn new(max_consecutive: u32) -> Self {
        Self {
            max_consecutive: max_consecutive.max(1),
            consecutive: 0,
        }
    }

    /// Record one accept error; true when the loop should give up.
    pub fn record_error(&mut self) -> bool {
        self.consecutive += 1;
        self.consecutive >= self.max_consecutive
    }

    pub fn record_success(&mut self) {
        self.consecutive = 0;
    }
}

// In-memory duplex (tests; Bluetooth-like stream)

struct Channel {
    buf: VecDeque<u8>,
    closed: bool,
}

struct Endpoint {
    incoming: Arc<(Mutex<Channel>, Condvar)>,
    outgoing: Arc<(Mutex<Channel>, Condvar)>,
}

/// A pair of connected in-memory streams with socket-like semantics: writes
/// appear on the peer, shutdown gives the peer EOF after it drains, clones
/// share the endpoint.
pub fn memory_pair() -> (Box<dyn TransportStream>, Box<dyn TransportStream>) {
    let a_to_b = Arc::new((
        Mutex::new(Channel {
            buf: VecDeque::new(),
            closed: false,
        }),
        Condvar::new(),
    ));
    let b_to_a = Arc::new((
        Mutex::new(Channel {
            buf: VecDeque::new(),
            closed: false,
        }),
        Condvar::new(),
    ));
    let a = MemoryStream {
        endpoint: Arc::new(Endpoint {
            incoming: b_to_a.clone(),
            outgoing: a_to_b.clone(),
        }),
    };
    let b = MemoryStream {
        endpoint: Arc::new(Endpoint {
            incoming: a_to_b,
            outgoing: b_to_a,
        }),
    };
    (Box::new(a), Box::new(b))
}

pub struct MemoryStream {
    endpoint: Arc<Endpoint>,
}

impl Read for MemoryStream {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let (lock, cvar) = &*self.endpoint.incoming;
        let mut channel = lock.lock().unwrap();
        loop {
            if !channel.buf.is_empty() {
                let n = out.len().min(channel.buf.len());
                for slot in &mut out[..n] {
                    *slot = channel.buf.pop_front().unwrap();
                }
                return Ok(n);
            }
            if channel.closed {
                return Ok(0);
            }
            channel = cvar.wait(channel).unwrap();
        }
    }
}

impl Write for MemoryStream {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let (lock, cvar) = &*self.endpoint.outgoing;
        let mut channel = lock.lock().unwrap();
        if channel.closed {
            return Err(io::Error::new(io::ErrorKind::BrokenPipe, "stream closed"));
        }
        channel.buf.extend(data.iter().copied());
        cvar.notify_all();
        Ok(data.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl TransportStream for MemoryStream {
    fn shutdown(&self) {
        for channel in [&self.endpoint.incoming, &self.endpoint.outgoing] {
            let (lock, cvar) = &**channel;
            lock.lock().unwrap().closed = true;
            cvar.notify_all();
        }
    }
    fn try_clone_box(&self) -> Result<Box<dyn TransportStream>> {
        Ok(Box::new(MemoryStream {
            endpoint: self.endpoint.clone(),
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    fn ip(a: u8, b: u8, c: u8, d: u8) -> Option<IpAddr> {
        Some(IpAddr::V4(Ipv4Addr::new(a, b, c, d)))
    }

    #[test]
    fn usb_classification_is_honest() {
        // Detected tethering subnet wins over any claim.
        assert_eq!(
            classify(StreamKind::Tcp, ip(192, 168, 42, 129), Some("usb")),
            ConnectionKind::Usb
        );
        // Tethering subnet alone can be a plain LAN: not USB.
        assert_eq!(
            classify(StreamKind::Tcp, ip(192, 168, 42, 7), None),
            ConnectionKind::Wifi
        );
        assert_eq!(
            classify(StreamKind::Tcp, ip(192, 168, 42, 7), Some("wifi")),
            ConnectionKind::Wifi
        );
        // USB claim over a LAN/QR address is not evidence: Wi-Fi.
        assert_eq!(
            classify(StreamKind::Tcp, ip(192, 168, 1, 20), Some("usb")),
            ConnectionKind::Wifi
        );
        // Plain LAN stays Wi-Fi; a bluetooth claim over TCP is not trusted.
        assert_eq!(
            classify(StreamKind::Tcp, ip(192, 168, 1, 20), None),
            ConnectionKind::Wifi
        );
        assert_eq!(
            classify(StreamKind::Tcp, ip(192, 168, 1, 20), Some("bluetooth")),
            ConnectionKind::Wifi
        );
        // adb reverse: the phone dials its own localhost, the desktop
        // sees a loopback peer. Loopback + explicit USB claim is USB;
        // loopback without the claim is not (a local test client is not
        // a phone on a cable).
        assert_eq!(
            classify(StreamKind::Tcp, ip(127, 0, 0, 1), Some("usb")),
            ConnectionKind::Usb
        );
        assert_eq!(
            classify(StreamKind::Tcp, ip(127, 0, 0, 1), None),
            ConnectionKind::Wifi
        );
        // Bluetooth socket is Bluetooth whatever the claim says.
        assert_eq!(
            classify(StreamKind::Bluetooth, None, Some("wifi")),
            ConnectionKind::Bluetooth
        );
        assert!(!is_usb_tethering_ip(IpAddr::V4(Ipv4Addr::new(
            192, 168, 43, 1
        )))); // hotspot subnet is not USB
    }

    #[test]
    fn pill_order_is_wifi_bluetooth_usb() {
        assert_eq!(
            ConnectionKind::PILL_ORDER.map(|k| k.as_str()),
            ["wifi", "bluetooth", "usb"]
        );
    }

    #[test]
    fn bluetooth_bind_and_connect_specs_are_winsock_correct() {
        // Bind: GUID_NULL + BT_PORT_ANY, never the service UUID.
        let bind = bluetooth_bind_spec();
        assert!(bind.service_class_id_is_null);
        assert_eq!(bind.port, 0xFFFF_FFFF);
        // Connect by UUID: UUID + port 0. By channel: GUID_NULL.
        let by_uuid = bluetooth_connect_spec(0);
        assert!(!by_uuid.service_class_id_is_null);
        assert_eq!(by_uuid.port, 0);
        let by_channel = bluetooth_connect_spec(7);
        assert!(by_channel.service_class_id_is_null);
        assert_eq!(by_channel.port, 7);
        assert!(valid_rfcomm_channel(1));
        assert!(valid_rfcomm_channel(30));
        assert!(!valid_rfcomm_channel(0));
        assert!(!valid_rfcomm_channel(31));
        assert!(!valid_rfcomm_channel(BT_PORT_ANY));
    }

    #[test]
    fn bluetooth_sdp_record_uses_the_bound_address_verbatim() {
        // Regression: the SDP record was registered with a fabricated
        // sockaddr (bt_addr 0, service UUID in the sockaddr) instead of
        // the getsockname result, and WSASetService rejected it, so a PC
        // with working Bluetooth reported "not available". The record
        // must carry the bound radio address, GUID_NULL and the channel;
        // the service UUID lives only in lpServiceClassId.
        let spec = bluetooth_sdp_addr_spec(0x0011_2233_4455, 9);
        assert_eq!(spec.bt_addr, 0x0011_2233_4455);
        assert!(spec.service_class_id_is_null);
        assert_eq!(spec.port, 9);
    }

    #[test]
    fn bluetooth_device_list_dedupes_and_orders_connected_first() {
        let device =
            |name: &str, address: &str, connected, authenticated, remembered| BluetoothDeviceInfo {
                name: name.into(),
                address: address.into(),
                connected,
                authenticated,
                remembered,
            };
        let merged = merge_bluetooth_devices(vec![
            device("Headphones", "AA:BB:CC:DD:EE:01", false, true, true),
            device("", "aa:bb:cc:dd:ee:02", false, false, false),
            device("My Phone", "AA:BB:CC:DD:EE:02", true, true, true),
            device("Keyboard", "AA:BB:CC:DD:EE:03", false, false, true),
        ]);
        assert_eq!(merged.len(), 3);
        assert_eq!(merged[0].name, "My Phone");
        assert!(merged[0].connected && merged[0].authenticated);
        assert_eq!(merged[1].name, "Headphones");
        assert_eq!(merged[2].name, "Keyboard");
    }

    #[test]
    fn bluetooth_availability_only_after_successful_bind() {
        let availability = BluetoothAvailability::new();
        assert!(!availability.is_available());
        assert!(availability.begin_attempt());
        // Binding is not available, and a second attempt cannot race.
        assert!(availability.is_binding());
        assert!(!availability.is_available());
        assert!(!availability.begin_attempt());
        // Failure: back to unavailable, retry is allowed, and the reason
        // is kept for the UI instead of a bare "not available".
        availability.mark_failed_with("bluetooth SDP register failed (WSA error 10022)".into());
        assert_eq!(
            availability.last_error().as_deref(),
            Some("bluetooth SDP register failed (WSA error 10022)")
        );
        assert!(!availability.is_available());
        assert!(availability.begin_attempt());
        availability.mark_available();
        assert!(availability.is_available());
        assert!(!availability.begin_attempt());
        // Success clears the stale failure reason.
        assert_eq!(availability.last_error(), None);
    }

    #[test]
    fn bluetooth_retry_during_binding_waits_for_real_outcome() {
        // A tab-open retry while the startup bind is still in flight used to
        // return the stale Binding false; it must wait and report the settled
        // result.
        let availability = BluetoothAvailability::new();
        assert!(availability.begin_attempt());
        let settler = availability.clone();
        let thread = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(50));
            settler.mark_available();
        });
        assert!(availability.wait_settled(Duration::from_secs(5)));
        thread.join().unwrap();
        // Failed bind settles to unavailable, and a retry may begin.
        let failed = BluetoothAvailability::new();
        assert!(failed.begin_attempt());
        let settler = failed.clone();
        let thread = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(20));
            settler.mark_failed();
        });
        assert!(!failed.wait_settled(Duration::from_secs(5)));
        thread.join().unwrap();
        assert!(failed.begin_attempt());
        // A bind that never settles times out instead of hanging.
        assert!(!failed.wait_settled(Duration::from_millis(30)));
    }

    #[test]
    fn bluetooth_listener_death_drops_availability_and_allows_rebind() {
        let availability = BluetoothAvailability::new();
        assert!(availability.begin_attempt());
        availability.mark_available();
        availability.mark_listener_dead();
        assert!(!availability.is_available());
        assert!(availability.begin_attempt(), "retry may rebind");
        availability.mark_available();
        assert!(availability.is_available());
        // Accept loop: transient errors reset on success; a run of
        // consecutive errors declares the listener dead.
        let mut tracker = AcceptFailureTracker::new(3);
        assert!(!tracker.record_error());
        assert!(!tracker.record_error());
        tracker.record_success();
        assert!(!tracker.record_error());
        assert!(!tracker.record_error());
        assert!(tracker.record_error());
    }

    #[test]
    fn memory_pair_carries_bytes_and_eof() {
        let (mut a, mut b) = memory_pair();
        a.write_all(b"hello").unwrap();
        let mut buf = [0u8; 5];
        b.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"hello");
        let clone = a.try_clone_box().unwrap();
        clone.shutdown();
        let mut one = [0u8; 1];
        assert_eq!(b.read(&mut one).unwrap(), 0, "peer must see EOF");
        assert!(b.write_all(b"x").is_err());
    }
}
