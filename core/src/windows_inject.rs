//! Windows text injection via SendInput + KEYEVENTF_UNICODE.

#![cfg(windows)]

use crate::keyboard::{InjectError, InjectOptions, TextInjector};
use crate::protocol::KeyKind;
use crate::settings::NewlineBehavior;
use std::ffi::c_void;

const INPUT_KEYBOARD: u32 = 1;
const KEYEVENTF_KEYUP: u32 = 0x0002;
const KEYEVENTF_UNICODE: u32 = 0x0004;
const KEYEVENTF_SCANCODE: u32 = 0x0008;

const VK_BACK: u16 = 0x08;
const VK_TAB: u16 = 0x09;
const VK_RETURN: u16 = 0x0D;
const VK_SHIFT: u16 = 0x10;
const VK_CONTROL: u16 = 0x11;
const VK_V: u16 = 0x56;

#[repr(C)]
#[derive(Clone, Copy)]
struct KeybdInput {
    w_vk: u16,
    w_scan: u16,
    dw_flags: u32,
    time: u32,
    dw_extra_info: usize,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct MouseInput {
    dx: i32,
    dy: i32,
    mouse_data: u32,
    dw_flags: u32,
    time: u32,
    dw_extra_info: usize,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct HardwareInput {
    u_msg: u32,
    w_param_l: u16,
    w_param_h: u16,
}

#[repr(C)]
#[derive(Clone, Copy)]
union InputUnion {
    ki: KeybdInput,
    mi: MouseInput,
    hi: HardwareInput,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct Input {
    input_type: u32,
    u: InputUnion,
}

// INPUT is 40 bytes on 64-bit Windows, 28 on 32-bit; SendInput checks cbSize,
// so a layout mistake would fail every call.
#[cfg(target_pointer_width = "64")]
const _: () = assert!(std::mem::size_of::<Input>() == 40);
#[cfg(target_pointer_width = "32")]
const _: () = assert!(std::mem::size_of::<Input>() == 28);

impl Input {
    fn key(vk: u16, flags: u32) -> Self {
        // Include the scan code (some apps/games read scancodes, not VKs);
        // fall back to VK-only when the layout has no mapping.
        let scan = unsafe { MapVirtualKeyW(vk as u32, 0) } as u16;
        Self {
            input_type: INPUT_KEYBOARD,
            u: InputUnion {
                ki: KeybdInput {
                    w_vk: vk,
                    w_scan: scan,
                    dw_flags: if scan != 0 {
                        flags | KEYEVENTF_SCANCODE
                    } else {
                        flags
                    },
                    time: 0,
                    dw_extra_info: 0,
                },
            },
        }
    }
    fn unicode(unit: u16, flags: u32) -> Self {
        Self {
            input_type: INPUT_KEYBOARD,
            u: InputUnion {
                ki: KeybdInput {
                    w_vk: 0,
                    w_scan: unit,
                    dw_flags: KEYEVENTF_UNICODE | flags,
                    time: 0,
                    dw_extra_info: 0,
                },
            },
        }
    }
}

#[link(name = "user32")]
extern "system" {
    fn SendInput(c_inputs: u32, p_inputs: *const Input, cb_size: i32) -> u32;
    fn GetForegroundWindow() -> *mut c_void;
    fn GetWindowThreadProcessId(hwnd: *mut c_void, process_id: *mut u32) -> u32;
    fn OpenClipboard(hwnd: *mut c_void) -> i32;
    fn CloseClipboard() -> i32;
    fn EmptyClipboard() -> i32;
    fn GetClipboardData(format: u32) -> *mut c_void;
    fn EnumClipboardFormats(format: u32) -> u32;
    fn MapVirtualKeyW(code: u32, map_type: u32) -> u32;
    fn SetClipboardData(format: u32, mem: *mut c_void) -> *mut c_void;
}

#[link(name = "kernel32")]
extern "system" {
    fn GetCurrentProcess() -> *mut c_void;
    fn OpenProcess(access: u32, inherit: i32, process_id: u32) -> *mut c_void;
    fn CloseHandle(handle: *mut c_void) -> i32;
    fn QueryFullProcessImageNameW(
        process: *mut c_void,
        flags: u32,
        name: *mut u16,
        size: *mut u32,
    ) -> i32;
    fn GlobalAlloc(flags: u32, bytes: usize) -> *mut c_void;
    fn GlobalFree(mem: *mut c_void) -> *mut c_void;
    fn GlobalLock(mem: *mut c_void) -> *mut c_void;
    fn GlobalUnlock(mem: *mut c_void) -> i32;
    fn GetLastError() -> u32;
}

#[link(name = "advapi32")]
extern "system" {
    fn OpenProcessToken(process: *mut c_void, access: u32, token: *mut *mut c_void) -> i32;
    fn GetTokenInformation(
        token: *mut c_void,
        class: u32,
        info: *mut c_void,
        length: u32,
        return_length: *mut u32,
    ) -> i32;
    fn GetSidSubAuthorityCount(sid: *mut c_void) -> *mut u8;
    fn GetSidSubAuthority(sid: *mut c_void, index: u32) -> *mut u32;
}

const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
const TOKEN_QUERY: u32 = 0x0008;
const TOKEN_INTEGRITY_LEVEL: u32 = 25;
const CF_UNICODETEXT: u32 = 13;
const GMEM_MOVEABLE: u32 = 0x0002;

/// Send one batch; a short count means UIPI or another block swallowed part
/// of it — report failure instead of pretending the text landed.
fn send_batch_counted(inputs: &[Input]) -> Result<(), (InjectError, usize)> {
    if inputs.is_empty() {
        return Ok(());
    }
    let sent = unsafe {
        SendInput(
            inputs.len() as u32,
            inputs.as_ptr(),
            std::mem::size_of::<Input>() as i32,
        )
    };
    if sent as usize != inputs.len() {
        return Err((
            InjectError::Failed(format!(
                "SendInput inserted {sent} of {} events (error {})",
                inputs.len(),
                unsafe { GetLastError() }
            )),
            sent as usize,
        ));
    }
    Ok(())
}

/// One indivisible unit (one char incl. its surrogate pair, one key chord)
/// plus what it contributes when it lands, so a mid-batch failure can report
/// the exact applied prefix / key count.
struct Group {
    inputs: Vec<Input>,
    applied_text: String,
    applied_keys: u32,
}

/// Accumulates whole groups and flushes before a group would cross the batch
/// cap, so a surrogate pair is never split across SendInput calls.
struct Batcher {
    groups: Vec<Group>,
    event_count: usize,
    applied_text: String,
    applied_keys: u32,
}

impl Batcher {
    fn new() -> Self {
        Self {
            groups: Vec::new(),
            event_count: 0,
            applied_text: String::new(),
            applied_keys: 0,
        }
    }
    fn push_group(&mut self, group: Group) -> Result<(), InjectError> {
        if !self.groups.is_empty() && self.event_count + group.inputs.len() > 512 {
            self.flush()?;
        }
        self.event_count += group.inputs.len();
        self.groups.push(group);
        Ok(())
    }
    fn flush(&mut self) -> Result<(), InjectError> {
        if self.groups.is_empty() {
            return Ok(());
        }
        let inputs: Vec<Input> = self
            .groups
            .iter()
            .flat_map(|g| g.inputs.iter().copied())
            .collect();
        match send_batch_counted(&inputs) {
            Ok(()) => {
                for group in self.groups.drain(..) {
                    self.applied_text.push_str(&group.applied_text);
                    self.applied_keys += group.applied_keys;
                }
                self.event_count = 0;
                Ok(())
            }
            Err((e, sent)) => {
                // Groups whose first event was inserted count as landed (a
                // unicode key-down types the char); only wholly-unstarted
                // groups are safe to resend.
                let mut offset = 0usize;
                for group in self.groups.drain(..) {
                    if offset < sent {
                        self.applied_text.push_str(&group.applied_text);
                        self.applied_keys += group.applied_keys;
                    }
                    offset += group.inputs.len();
                }
                self.event_count = 0;
                if self.applied_text.is_empty() && self.applied_keys == 0 {
                    Err(e)
                } else {
                    Err(InjectError::Partial {
                        message: e.to_string(),
                        applied_text: std::mem::take(&mut self.applied_text),
                        applied_keys: std::mem::take(&mut self.applied_keys),
                    })
                }
            }
        }
    }
}

fn key_events(vk: u16, out: &mut Vec<Input>) {
    out.push(Input::key(vk, 0));
    out.push(Input::key(vk, KEYEVENTF_KEYUP));
}

fn enter_events(options: InjectOptions, out: &mut Vec<Input>) {
    if options.newline == NewlineBehavior::ShiftEnter {
        out.push(Input::key(VK_SHIFT, 0));
        key_events(VK_RETURN, out);
        out.push(Input::key(VK_SHIFT, KEYEVENTF_KEYUP));
    } else {
        key_events(VK_RETURN, out);
    }
}

/// Integrity RID of a process token (medium = 0x2000, high = 0x3000).
fn integrity_rid(process: *mut c_void) -> Option<u32> {
    unsafe {
        let mut token: *mut c_void = std::ptr::null_mut();
        if OpenProcessToken(process, TOKEN_QUERY, &mut token) == 0 {
            return None;
        }
        let mut needed: u32 = 0;
        GetTokenInformation(
            token,
            TOKEN_INTEGRITY_LEVEL,
            std::ptr::null_mut(),
            0,
            &mut needed,
        );
        if needed == 0 {
            CloseHandle(token);
            return None;
        }
        let mut buf = vec![0u8; needed as usize];
        let ok = GetTokenInformation(
            token,
            TOKEN_INTEGRITY_LEVEL,
            buf.as_mut_ptr() as *mut c_void,
            needed,
            &mut needed,
        );
        CloseHandle(token);
        if ok == 0 {
            return None;
        }
        // TOKEN_MANDATORY_LABEL { SID_AND_ATTRIBUTES { Sid, Attributes } }
        let sid = *(buf.as_ptr() as *const *mut c_void);
        if sid.is_null() {
            return None;
        }
        let count = *GetSidSubAuthorityCount(sid) as u32;
        if count == 0 {
            return None;
        }
        Some(*GetSidSubAuthority(sid, count - 1))
    }
}

/// True when the foreground window belongs to a more privileged process than
/// us, i.e.
fn foreground_is_elevated() -> bool {
    unsafe {
        let hwnd = GetForegroundWindow();
        if hwnd.is_null() {
            return false;
        }
        let mut pid: u32 = 0;
        GetWindowThreadProcessId(hwnd, &mut pid);
        if pid == 0 {
            return false;
        }
        let process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if process.is_null() {
            // Cannot query it: unknown, not proof of elevation (could be a
            // protected/system process).
            return false;
        }
        let theirs = integrity_rid(process);
        CloseHandle(process);
        let ours = integrity_rid(GetCurrentProcess());
        match (theirs, ours) {
            (Some(t), Some(o)) => t > o,
            // Unknown on either side: let SendInput's own result decide.
            _ => false,
        }
    }
}

fn foreground_exe_name() -> Option<String> {
    unsafe {
        let hwnd = GetForegroundWindow();
        if hwnd.is_null() {
            return None;
        }
        let mut pid: u32 = 0;
        GetWindowThreadProcessId(hwnd, &mut pid);
        if pid == 0 {
            return None;
        }
        let process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if process.is_null() {
            return None;
        }
        let mut buf = vec![0u16; 1024];
        let mut size = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(process, 0, buf.as_mut_ptr(), &mut size);
        CloseHandle(process);
        if ok == 0 {
            return None;
        }
        let path = String::from_utf16_lossy(&buf[..size as usize]);
        path.rsplit(['\\', '/'])
            .next()
            .map(|name| name.to_lowercase())
    }
}

/// The real Windows injector.
#[derive(Default)]
pub struct WindowsInjector;

impl WindowsInjector {
    pub fn new() -> Self {
        Self
    }

    fn check_elevated(&self) -> Result<(), InjectError> {
        if foreground_is_elevated() {
            Err(InjectError::ElevatedWindow)
        } else {
            Ok(())
        }
    }
}

impl TextInjector for WindowsInjector {
    fn insert_text(&mut self, text: &str, options: InjectOptions) -> Result<(), InjectError> {
        self.check_elevated()?;
        let mut batcher = Batcher::new();
        let mut chars = text.chars().peekable();
        while let Some(c) = chars.next() {
            let mut inputs: Vec<Input> = Vec::with_capacity(4);
            let mut segment = c.to_string();
            match c {
                '\r' => {
                    if chars.peek() == Some(&'\n') {
                        chars.next();
                        segment.push('\n');
                    }
                    enter_events(options, &mut inputs);
                }
                '\n' => enter_events(options, &mut inputs),
                '\t' => key_events(VK_TAB, &mut inputs),
                _ => {
                    let mut units = [0u16; 2];
                    for unit in c.encode_utf16(&mut units) {
                        inputs.push(Input::unicode(*unit, 0));
                        inputs.push(Input::unicode(*unit, KEYEVENTF_KEYUP));
                    }
                }
            }
            batcher.push_group(Group {
                inputs,
                applied_text: segment,
                applied_keys: 0,
            })?;
        }
        batcher.flush()
    }

    fn key(&mut self, key: KeyKind, count: u32, options: InjectOptions) -> Result<(), InjectError> {
        self.check_elevated()?;
        let mut batcher = Batcher::new();
        for _ in 0..count {
            let mut inputs: Vec<Input> = Vec::with_capacity(4);
            match key {
                KeyKind::Backspace => key_events(VK_BACK, &mut inputs),
                KeyKind::Tab => key_events(VK_TAB, &mut inputs),
                KeyKind::Enter => enter_events(options, &mut inputs),
            }
            batcher.push_group(Group {
                inputs,
                applied_text: String::new(),
                applied_keys: 1,
            })?;
        }
        batcher.flush()
    }

    fn paste_text(&mut self, text: &str, _options: InjectOptions) -> Result<(), InjectError> {
        self.check_elevated()?;
        // Never destroy non-text clipboard content (image, files): refuse the
        // paste; the caller falls back to typing.
        if clipboard_has_non_text() {
            return Err(InjectError::Failed(
                "clipboard holds non-text content; typing instead".into(),
            ));
        }
        let saved = clipboard_read_text();
        clipboard_write_text(text)?;
        let mut inputs = Vec::new();
        inputs.push(Input::key(VK_CONTROL, 0));
        key_events(VK_V, &mut inputs);
        inputs.push(Input::key(VK_CONTROL, KEYEVENTF_KEYUP));
        let result = match send_batch_counted(&inputs) {
            Ok(()) => Ok(()),
            Err((e, sent)) => {
                // Ctrl down + V down inserted = the paste landed.
                Err(InjectError::Partial {
                    message: e.to_string(),
                    applied_text: if sent >= 2 {
                        text.to_string()
                    } else {
                        String::new()
                    },
                    applied_keys: 0,
                })
            }
        };
        // Give the target app a moment to read the clipboard before restoring
        // what was there.
        std::thread::sleep(std::time::Duration::from_millis(80));
        match &saved {
            Some(previous) => {
                let _ = clipboard_write_text(previous);
            }
            None => {
                let _ = clipboard_clear();
            }
        }
        result
    }

    fn foreground_app(&self) -> Option<String> {
        foreground_exe_name()
    }
}

/// True when the clipboard holds anything beyond plain text formats (image,
/// file list, rich text...), which paste would destroy.
fn clipboard_has_non_text() -> bool {
    // CF_TEXT=1, CF_OEMTEXT=7, CF_UNICODETEXT=13, CF_LOCALE=16.
    const TEXT_FORMATS: [u32; 4] = [1, 7, 13, 16];
    if open_clipboard_retry().is_err() {
        return true; // cannot inspect: do not risk destroying it
    }
    let mut non_text = false;
    unsafe {
        let mut format = EnumClipboardFormats(0);
        while format != 0 {
            if !TEXT_FORMATS.contains(&format) {
                non_text = true;
                break;
            }
            format = EnumClipboardFormats(format);
        }
        CloseClipboard();
    }
    non_text
}

fn open_clipboard_retry() -> Result<(), InjectError> {
    for attempt in 0..10 {
        if unsafe { OpenClipboard(std::ptr::null_mut()) } != 0 {
            return Ok(());
        }
        if attempt < 9 {
            std::thread::sleep(std::time::Duration::from_millis(20));
        }
    }
    Err(InjectError::Failed("clipboard is busy".into()))
}

fn clipboard_read_text() -> Option<String> {
    if open_clipboard_retry().is_err() {
        return None;
    }
    let text = unsafe {
        let handle = GetClipboardData(CF_UNICODETEXT);
        if handle.is_null() {
            None
        } else {
            let ptr = GlobalLock(handle) as *const u16;
            if ptr.is_null() {
                None
            } else {
                let mut len = 0usize;
                while *ptr.add(len) != 0 {
                    len += 1;
                }
                let units = std::slice::from_raw_parts(ptr, len);
                let text = String::from_utf16_lossy(units);
                GlobalUnlock(handle);
                Some(text)
            }
        }
    };
    unsafe { CloseClipboard() };
    text
}

fn clipboard_write_text(text: &str) -> Result<(), InjectError> {
    open_clipboard_retry()?;
    let result = (|| {
        let units: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
        let bytes = units.len() * 2;
        unsafe {
            if EmptyClipboard() == 0 {
                return Err(InjectError::Failed("could not clear clipboard".into()));
            }
            let mem = GlobalAlloc(GMEM_MOVEABLE, bytes);
            if mem.is_null() {
                return Err(InjectError::Failed("clipboard allocation failed".into()));
            }
            let ptr = GlobalLock(mem) as *mut u16;
            if ptr.is_null() {
                GlobalFree(mem);
                return Err(InjectError::Failed("clipboard lock failed".into()));
            }
            std::ptr::copy_nonoverlapping(units.as_ptr(), ptr, units.len());
            GlobalUnlock(mem);
            if SetClipboardData(CF_UNICODETEXT, mem).is_null() {
                GlobalFree(mem);
                return Err(InjectError::Failed("could not set clipboard".into()));
            }
            // Ownership of `mem` moved to the system.
            Ok(())
        }
    })();
    unsafe { CloseClipboard() };
    result
}

fn clipboard_clear() -> Result<(), InjectError> {
    open_clipboard_retry()?;
    let ok = unsafe { EmptyClipboard() } != 0;
    unsafe { CloseClipboard() };
    if ok {
        Ok(())
    } else {
        Err(InjectError::Failed("could not clear clipboard".into()))
    }
}
