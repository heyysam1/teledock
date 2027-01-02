//! Windows Bluetooth Classic RFCOMM/SPP listener.

#![cfg(windows)]

use crate::error::{CoreError, Result};
use crate::transport::{
    bluetooth_bind_spec, bluetooth_connect_spec, bluetooth_sdp_addr_spec, merge_bluetooth_devices,
    valid_rfcomm_channel, BluetoothDeviceInfo, TransportStream,
};
use std::ffi::c_void;
use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

/// Tele Dock SPP service UUID. The Android app uses the same string:
/// 8e2f4a10-7b3c-4d5e-9a1f-2c6b8d0e4f51
pub const SPP_SERVICE_UUID: &str = "8e2f4a10-7b3c-4d5e-9a1f-2c6b8d0e4f51";

const AF_BTH: i32 = 32;
const SOCK_STREAM: i32 = 1;
const BTHPROTO_RFCOMM: i32 = 3;
const SOL_SOCKET: i32 = 0xFFFF;
const SO_RCVTIMEO: i32 = 0x1006;
const SO_SNDTIMEO: i32 = 0x1005;
const SD_BOTH: i32 = 2;
const INVALID_SOCKET: usize = usize::MAX;
const SOCKET_ERROR: i32 = -1;
const NS_BTH: u32 = 16;
const RNRSERVICE_REGISTER: u32 = 0;
const RNRSERVICE_DELETE: u32 = 2;

#[repr(C)]
#[derive(Clone, Copy)]
struct Guid {
    data1: u32,
    data2: u16,
    data3: u16,
    data4: [u8; 8],
}

const GUID_NULL: Guid = Guid {
    data1: 0,
    data2: 0,
    data3: 0,
    data4: [0; 8],
};

const SPP_GUID: Guid = Guid {
    data1: 0x8e2f4a10,
    data2: 0x7b3c,
    data3: 0x4d5e,
    data4: [0x9a, 0x1f, 0x2c, 0x6b, 0x8d, 0x0e, 0x4f, 0x51],
};

#[repr(C)]
#[derive(Clone, Copy)]
struct SockaddrBth {
    address_family: u16,
    bt_addr: u64,
    service_class_id: Guid,
    port: u32,
}

#[repr(C)]
struct SocketAddress {
    sockaddr: *mut c_void,
    sockaddr_length: i32,
}

#[repr(C)]
struct CsAddrInfo {
    local_addr: SocketAddress,
    remote_addr: SocketAddress,
    socket_type: i32,
    protocol: i32,
}

#[repr(C)]
struct WsaQuerySetW {
    size: u32,
    service_instance_name: *mut u16,
    service_class_id: *mut Guid,
    version: *mut c_void,
    comment: *mut u16,
    name_space: u32,
    ns_provider_id: *mut Guid,
    context: *mut u16,
    number_of_protocols: u32,
    protocols: *mut c_void,
    query_string: *mut u16,
    number_of_cs_addrs: u32,
    cs_addr_buffer: *mut CsAddrInfo,
    output_flags: u32,
    blob: *mut c_void,
}

#[link(name = "ws2_32")]
extern "system" {
    fn WSAStartup(version: u16, data: *mut u8) -> i32;
    fn WSACleanup() -> i32;
    fn WSAGetLastError() -> i32;
    fn socket(af: i32, socket_type: i32, protocol: i32) -> usize;
    fn bind(s: usize, addr: *const SockaddrBth, len: i32) -> i32;
    fn listen(s: usize, backlog: i32) -> i32;
    fn accept(s: usize, addr: *mut SockaddrBth, len: *mut i32) -> usize;
    fn connect(s: usize, addr: *const SockaddrBth, len: i32) -> i32;
    fn getsockname(s: usize, addr: *mut SockaddrBth, len: *mut i32) -> i32;
    fn recv(s: usize, buf: *mut u8, len: i32, flags: i32) -> i32;
    fn send(s: usize, buf: *const u8, len: i32, flags: i32) -> i32;
    fn shutdown(s: usize, how: i32) -> i32;
    fn closesocket(s: usize) -> i32;
    fn setsockopt(s: usize, level: i32, name: i32, value: *const u8, len: i32) -> i32;
    fn WSASetServiceW(query_set: *mut WsaQuerySetW, operation: u32, flags: u32) -> i32;
}

fn last_error(what: &str) -> CoreError {
    CoreError::Io(io::Error::new(
        io::ErrorKind::Other,
        format!("{what} failed (WSA error {})", unsafe { WSAGetLastError() }),
    ))
}

fn ensure_winsock() -> Result<()> {
    // WSADATA is 408 bytes on 64-bit; a generous buffer is fine.
    let mut data = vec![0u8; 512];
    let rc = unsafe { WSAStartup(0x0202, data.as_mut_ptr()) };
    if rc != 0 {
        return Err(CoreError::Io(io::Error::new(
            io::ErrorKind::Other,
            format!("WSAStartup failed ({rc})"),
        )));
    }
    Ok(())
}

struct SocketHandle {
    socket: usize,
    shut_down: AtomicBool,
}

impl Drop for SocketHandle {
    fn drop(&mut self) {
        unsafe {
            shutdown(self.socket, SD_BOTH);
            closesocket(self.socket);
        }
    }
}

/// One RFCOMM stream. Clones share the socket; shutting any clone down shuts
/// the stream (same semantics as a TCP socket clone).
pub struct BluetoothStream {
    handle: Arc<SocketHandle>,
}

impl BluetoothStream {
    fn new(socket: usize) -> Self {
        Self {
            handle: Arc::new(SocketHandle {
                socket,
                shut_down: AtomicBool::new(false),
            }),
        }
    }

    fn set_timeout(&self, name: i32, timeout: Option<Duration>) -> Result<()> {
        let ms: u32 = timeout.map(|d| d.as_millis() as u32).unwrap_or(0);
        let rc = unsafe {
            setsockopt(
                self.handle.socket,
                SOL_SOCKET,
                name,
                &ms as *const u32 as *const u8,
                4,
            )
        };
        if rc == SOCKET_ERROR {
            return Err(last_error("setsockopt timeout"));
        }
        Ok(())
    }
}

impl Read for BluetoothStream {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let n = unsafe {
            recv(
                self.handle.socket,
                out.as_mut_ptr(),
                out.len().min(i32::MAX as usize) as i32,
                0,
            )
        };
        if n == SOCKET_ERROR {
            let code = unsafe { WSAGetLastError() };
            // WSAETIMEDOUT (10060) / WSAEWOULDBLOCK (10035) map to the same
            // WouldBlock/TimedOut the TCP path surfaces.
            let kind = if code == 10060 {
                io::ErrorKind::TimedOut
            } else if code == 10035 {
                io::ErrorKind::WouldBlock
            } else {
                io::ErrorKind::Other
            };
            return Err(io::Error::new(kind, format!("bluetooth recv error {code}")));
        }
        Ok(n as usize)
    }
}

impl Write for BluetoothStream {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let n = unsafe {
            send(
                self.handle.socket,
                data.as_ptr(),
                data.len().min(i32::MAX as usize) as i32,
                0,
            )
        };
        if n == SOCKET_ERROR {
            let code = unsafe { WSAGetLastError() };
            return Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                format!("bluetooth send error {code}"),
            ));
        }
        Ok(n as usize)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl TransportStream for BluetoothStream {
    fn shutdown(&self) {
        if !self.handle.shut_down.swap(true, Ordering::SeqCst) {
            unsafe { shutdown(self.handle.socket, SD_BOTH) };
        }
    }
    fn set_read_timeout(&self, timeout: Option<Duration>) -> Result<()> {
        self.set_timeout(SO_RCVTIMEO, timeout)
    }
    fn set_write_timeout(&self, timeout: Option<Duration>) -> Result<()> {
        self.set_timeout(SO_SNDTIMEO, timeout)
    }
    fn try_clone_box(&self) -> Result<Box<dyn TransportStream>> {
        Ok(Box::new(BluetoothStream {
            handle: self.handle.clone(),
        }))
    }
}

/// RFCOMM server: binds a dynamic channel, registers the SDP record so the
/// phone can find it by UUID, and accepts connections.
pub struct BluetoothListener {
    socket: usize,
    channel: u32,
    /// The bound local address exactly as getsockname returned it (radio
    /// address + assigned channel). SDP registration must use this
    /// verbatim; see transport::bluetooth_sdp_addr_spec.
    bound_addr: SockaddrBth,
    registered: bool,
}

impl BluetoothListener {
    pub fn bind() -> Result<Self> {
        ensure_winsock()?;
        let socket = unsafe { socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM) };
        if socket == INVALID_SOCKET {
            return Err(last_error("bluetooth socket"));
        }
        // Winsock server bind: GUID_NULL + BT_PORT_ANY assigns a dynamic
        // RFCOMM channel.
        let spec = bluetooth_bind_spec();
        let addr = SockaddrBth {
            address_family: AF_BTH as u16,
            bt_addr: 0, // any local radio
            service_class_id: if spec.service_class_id_is_null {
                GUID_NULL
            } else {
                SPP_GUID
            },
            port: spec.port,
        };
        let len = std::mem::size_of::<SockaddrBth>() as i32;
        if unsafe { bind(socket, &addr, len) } == SOCKET_ERROR {
            let e = last_error("bluetooth bind");
            unsafe { closesocket(socket) };
            return Err(e);
        }
        if unsafe { listen(socket, 4) } == SOCKET_ERROR {
            let e = last_error("bluetooth listen");
            unsafe { closesocket(socket) };
            return Err(e);
        }
        // Learn the assigned channel and the radio address for the SDP
        // record. A failed getsockname is fatal: without the real bound
        // address there is nothing valid to register.
        let mut bound = addr;
        let mut bound_len = len;
        if unsafe { getsockname(socket, &mut bound, &mut bound_len) } == SOCKET_ERROR {
            let e = last_error("bluetooth getsockname");
            unsafe { closesocket(socket) };
            return Err(e);
        }
        let channel = bound.port;
        if !valid_rfcomm_channel(channel) {
            unsafe { closesocket(socket) };
            return Err(CoreError::Io(io::Error::new(
                io::ErrorKind::Other,
                format!("bluetooth bind assigned no valid RFCOMM channel ({channel})"),
            )));
        }
        let mut listener = Self {
            socket,
            channel,
            bound_addr: bound,
            registered: false,
        };
        listener.register_sdp()?;
        Ok(listener)
    }

    pub fn channel(&self) -> u32 {
        self.channel
    }

    fn query_set(
        &self,
        addr: &mut SockaddrBth,
        cs_addr: &mut CsAddrInfo,
        name: &mut Vec<u16>,
        guid: &mut Guid,
    ) -> WsaQuerySetW {
        *cs_addr = CsAddrInfo {
            local_addr: SocketAddress {
                sockaddr: addr as *mut SockaddrBth as *mut c_void,
                sockaddr_length: std::mem::size_of::<SockaddrBth>() as i32,
            },
            remote_addr: SocketAddress {
                sockaddr: std::ptr::null_mut(),
                sockaddr_length: 0,
            },
            socket_type: SOCK_STREAM,
            protocol: BTHPROTO_RFCOMM,
        };
        WsaQuerySetW {
            size: std::mem::size_of::<WsaQuerySetW>() as u32,
            service_instance_name: name.as_mut_ptr(),
            service_class_id: guid,
            version: std::ptr::null_mut(),
            comment: std::ptr::null_mut(),
            name_space: NS_BTH,
            ns_provider_id: std::ptr::null_mut(),
            context: std::ptr::null_mut(),
            number_of_protocols: 0,
            protocols: std::ptr::null_mut(),
            query_string: std::ptr::null_mut(),
            number_of_cs_addrs: 1,
            cs_addr_buffer: cs_addr,
            output_flags: 0,
            blob: std::ptr::null_mut(),
        }
    }

    fn register_sdp(&mut self) -> Result<()> {
        let spec = bluetooth_sdp_addr_spec(self.bound_addr.bt_addr, self.channel);
        let mut addr = SockaddrBth {
            address_family: AF_BTH as u16,
            bt_addr: spec.bt_addr,
            service_class_id: if spec.service_class_id_is_null {
                GUID_NULL
            } else {
                SPP_GUID
            },
            port: spec.port,
        };
        let mut cs_addr = CsAddrInfo {
            local_addr: SocketAddress {
                sockaddr: std::ptr::null_mut(),
                sockaddr_length: 0,
            },
            remote_addr: SocketAddress {
                sockaddr: std::ptr::null_mut(),
                sockaddr_length: 0,
            },
            socket_type: 0,
            protocol: 0,
        };
        let mut name: Vec<u16> = "Tele Dock"
            .encode_utf16()
            .chain(std::iter::once(0))
            .collect();
        let mut guid = SPP_GUID;
        let mut query = self.query_set(&mut addr, &mut cs_addr, &mut name, &mut guid);
        let rc = unsafe { WSASetServiceW(&mut query, RNRSERVICE_REGISTER, 0) };
        if rc == SOCKET_ERROR {
            return Err(last_error("bluetooth SDP register"));
        }
        self.registered = true;
        Ok(())
    }

    fn deregister_sdp(&mut self) {
        if !self.registered {
            return;
        }
        // Delete must present the same address that was registered.
        let spec = bluetooth_sdp_addr_spec(self.bound_addr.bt_addr, self.channel);
        let mut addr = SockaddrBth {
            address_family: AF_BTH as u16,
            bt_addr: spec.bt_addr,
            service_class_id: if spec.service_class_id_is_null {
                GUID_NULL
            } else {
                SPP_GUID
            },
            port: spec.port,
        };
        let mut cs_addr = CsAddrInfo {
            local_addr: SocketAddress {
                sockaddr: std::ptr::null_mut(),
                sockaddr_length: 0,
            },
            remote_addr: SocketAddress {
                sockaddr: std::ptr::null_mut(),
                sockaddr_length: 0,
            },
            socket_type: 0,
            protocol: 0,
        };
        let mut name: Vec<u16> = "Tele Dock"
            .encode_utf16()
            .chain(std::iter::once(0))
            .collect();
        let mut guid = SPP_GUID;
        let mut query = self.query_set(&mut addr, &mut cs_addr, &mut name, &mut guid);
        unsafe { WSASetServiceW(&mut query, RNRSERVICE_DELETE, 0) };
        self.registered = false;
    }

    /// Block until a phone connects over RFCOMM.
    pub fn accept(&self) -> Result<BluetoothStream> {
        let mut addr = SockaddrBth {
            address_family: AF_BTH as u16,
            bt_addr: 0,
            service_class_id: GUID_NULL,
            port: 0,
        };
        let mut len = std::mem::size_of::<SockaddrBth>() as i32;
        let socket = unsafe { accept(self.socket, &mut addr, &mut len) };
        if socket == INVALID_SOCKET {
            return Err(last_error("bluetooth accept"));
        }
        Ok(BluetoothStream::new(socket))
    }
}

impl Drop for BluetoothListener {
    fn drop(&mut self) {
        self.deregister_sdp();
        unsafe {
            closesocket(self.socket);
            WSACleanup();
        }
    }
}

/// Connect to a phone's RFCOMM service by Bluetooth address (desktop as
/// client; the normal direction is phone -> desktop listener above).
pub fn connect_bluetooth(bt_addr: u64, channel: u32) -> Result<BluetoothStream> {
    ensure_winsock()?;
    let socket = unsafe { socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM) };
    if socket == INVALID_SOCKET {
        return Err(last_error("bluetooth socket"));
    }
    // Connect by UUID (channel 0) or by channel, never both.
    let spec = bluetooth_connect_spec(channel);
    let addr = SockaddrBth {
        address_family: AF_BTH as u16,
        bt_addr,
        service_class_id: if spec.service_class_id_is_null {
            GUID_NULL
        } else {
            SPP_GUID
        },
        port: spec.port,
    };
    let len = std::mem::size_of::<SockaddrBth>() as i32;
    if unsafe { connect(socket, &addr, len) } == SOCKET_ERROR {
        let e = last_error("bluetooth connect");
        unsafe { closesocket(socket) };
        return Err(e);
    }
    Ok(BluetoothStream::new(socket))
}

// Radio + device enumeration (BluetoothAPIs.dll). This is what lets the
// desktop Bluetooth tab show the devices Windows knows about instead of
// only claiming availability, and lets it tell "no radio" apart from
// "listener failed".

const BLUETOOTH_MAX_NAME_SIZE: usize = 248;

#[repr(C)]
struct BluetoothFindRadioParams {
    size: u32,
}

#[repr(C)]
struct BluetoothRadioInfo {
    size: u32,
    address: u64,
    name: [u16; BLUETOOTH_MAX_NAME_SIZE],
    class_of_device: u32,
    lmp_subversion: u16,
    manufacturer: u16,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct SystemTime {
    year: u16,
    month: u16,
    day_of_week: u16,
    day: u16,
    hour: u16,
    minute: u16,
    second: u16,
    milliseconds: u16,
}

#[repr(C)]
struct BluetoothDeviceInfoRaw {
    size: u32,
    address: u64,
    class_of_device: u32,
    connected: i32,
    remembered: i32,
    authenticated: i32,
    last_seen: SystemTime,
    last_used: SystemTime,
    name: [u16; BLUETOOTH_MAX_NAME_SIZE],
}

#[repr(C)]
struct BluetoothDeviceSearchParams {
    size: u32,
    return_authenticated: i32,
    return_remembered: i32,
    return_unknown: i32,
    return_connected: i32,
    issue_inquiry: i32,
    timeout_multiplier: u8,
    radio: *mut c_void,
}

// Layout guards: a wrong struct size makes every enumeration call fail
// silently, which is exactly the class of bug this file already had.
const _: () = assert!(std::mem::size_of::<SockaddrBth>() == 40);
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<WsaQuerySetW>() == 120);
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<BluetoothDeviceInfoRaw>() == 560);
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<BluetoothDeviceSearchParams>() == 40);
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<BluetoothRadioInfo>() == 520);

#[link(name = "BluetoothAPIs")]
extern "system" {
    fn BluetoothFindFirstRadio(
        params: *const BluetoothFindRadioParams,
        radio: *mut *mut c_void,
    ) -> *mut c_void;
    fn BluetoothFindRadioClose(find: *mut c_void) -> i32;
    fn BluetoothGetRadioInfo(radio: *mut c_void, info: *mut BluetoothRadioInfo) -> u32;
    fn BluetoothFindFirstDevice(
        params: *const BluetoothDeviceSearchParams,
        device: *mut BluetoothDeviceInfoRaw,
    ) -> *mut c_void;
    fn BluetoothFindNextDevice(find: *mut c_void, device: *mut BluetoothDeviceInfoRaw) -> i32;
    fn BluetoothFindDeviceClose(find: *mut c_void) -> i32;
}

#[link(name = "kernel32")]
extern "system" {
    fn GetLastError() -> u32;
    fn CloseHandle(handle: *mut c_void) -> i32;
}

fn wide_name(name: &[u16]) -> String {
    let end = name.iter().position(|&c| c == 0).unwrap_or(name.len());
    String::from_utf16_lossy(&name[..end]).trim().to_string()
}

fn format_bt_address(address: u64) -> String {
    let b = address.to_be_bytes();
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        b[2], b[3], b[4], b[5], b[6], b[7]
    )
}

/// The local radio, when Windows has one: (name, address). None means no
/// Bluetooth radio is present/enabled at the OS level, which the UI must
/// say instead of the generic "not available".
pub fn bluetooth_radio() -> Option<(String, String)> {
    let params = BluetoothFindRadioParams {
        size: std::mem::size_of::<BluetoothFindRadioParams>() as u32,
    };
    let mut radio: *mut c_void = std::ptr::null_mut();
    let find = unsafe { BluetoothFindFirstRadio(&params, &mut radio) };
    if find.is_null() || radio.is_null() {
        return None;
    }
    let mut info = BluetoothRadioInfo {
        size: std::mem::size_of::<BluetoothRadioInfo>() as u32,
        address: 0,
        name: [0; BLUETOOTH_MAX_NAME_SIZE],
        class_of_device: 0,
        lmp_subversion: 0,
        manufacturer: 0,
    };
    let rc = unsafe { BluetoothGetRadioInfo(radio, &mut info) };
    unsafe {
        CloseHandle(radio);
        BluetoothFindRadioClose(find);
    }
    if rc != 0 {
        // A radio exists even if its info call failed; presence is the
        // fact the UI needs.
        return Some((String::new(), String::new()));
    }
    Some((wide_name(&info.name), format_bt_address(info.address)))
}

/// Devices Windows knows: authenticated, remembered and connected ones
/// always; with `inquiry`, also a live discovery scan (about
/// `timeout_multiplier * 1.28s`, here ~5s) for nearby discoverable
/// devices. Blocking; callers run it off the UI thread.
pub fn list_bluetooth_devices(inquiry: bool) -> Vec<BluetoothDeviceInfo> {
    let params = BluetoothDeviceSearchParams {
        size: std::mem::size_of::<BluetoothDeviceSearchParams>() as u32,
        return_authenticated: 1,
        return_remembered: 1,
        return_unknown: if inquiry { 1 } else { 0 },
        return_connected: 1,
        issue_inquiry: if inquiry { 1 } else { 0 },
        // Ignored without inquiry; 4 * 1.28s is long enough for a phone
        // in discoverable mode without making the tab feel stuck.
        timeout_multiplier: 4,
        radio: std::ptr::null_mut(),
    };
    let blank = || BluetoothDeviceInfoRaw {
        size: std::mem::size_of::<BluetoothDeviceInfoRaw>() as u32,
        address: 0,
        class_of_device: 0,
        connected: 0,
        remembered: 0,
        authenticated: 0,
        last_seen: SystemTime {
            year: 0,
            month: 0,
            day_of_week: 0,
            day: 0,
            hour: 0,
            minute: 0,
            second: 0,
            milliseconds: 0,
        },
        last_used: SystemTime {
            year: 0,
            month: 0,
            day_of_week: 0,
            day: 0,
            hour: 0,
            minute: 0,
            second: 0,
            milliseconds: 0,
        },
        name: [0; BLUETOOTH_MAX_NAME_SIZE],
    };
    let mut devices = Vec::new();
    let mut raw = blank();
    let find = unsafe { BluetoothFindFirstDevice(&params, &mut raw) };
    if find.is_null() {
        // ERROR_NO_MORE_ITEMS (259) is the normal "none known" answer.
        let _ = unsafe { GetLastError() };
        return devices;
    }
    loop {
        let address = format_bt_address(raw.address);
        let name = wide_name(&raw.name);
        devices.push(BluetoothDeviceInfo {
            name: if name.is_empty() {
                address.clone()
            } else {
                name
            },
            address,
            connected: raw.connected != 0,
            authenticated: raw.authenticated != 0,
            remembered: raw.remembered != 0,
        });
        raw = blank();
        if unsafe { BluetoothFindNextDevice(find, &mut raw) } == 0 {
            break;
        }
    }
    unsafe { BluetoothFindDeviceClose(find) };
    merge_bluetooth_devices(devices)
}
