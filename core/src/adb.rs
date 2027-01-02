//! USB over adb: the desktop finds the phone through adb, sets up
//! `adb reverse tcp:<port> tcp:<port>`, and the phone then dials its own
//! 127.0.0.1:<port>. No IP address is typed anywhere, no tethering, and
//! the session that arrives is the same Noise session as every other
//! path: pairing (QR/code once, then the paired key) still gates it.
//! adb only moves bytes; it grants nothing by itself.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

/// Android package/activity the desktop opens on the phone after Start,
/// so the user only has to tap Connect over USB there.
pub const ANDROID_PACKAGE: &str = "com.teledock.app";
pub const ANDROID_ACTIVITY: &str = "com.teledock.app/.MainActivity";

const ADB_TIMEOUT: Duration = Duration::from_secs(15);
const ADB_LIST_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct AdbDevice {
    pub serial: String,
    /// adb state: "device" (ready), "unauthorized", "offline", ...
    pub state: String,
    /// Human label from `devices -l` (model, else product/device, else
    /// the serial).
    pub label: String,
}

impl AdbDevice {
    pub fn is_ready(&self) -> bool {
        self.state == "device"
    }
}

/// Parse `adb devices -l` output. Daemon chatter lines ("* daemon ...")
/// and the header are skipped; a device line is
/// `<serial>\t<state> [key:value ...]`.
pub fn parse_adb_devices(output: &str) -> Vec<AdbDevice> {
    let mut devices = Vec::new();
    for line in output.lines() {
        let line = line.trim_end();
        if line.is_empty() || line.starts_with('*') || line.starts_with("List of devices") {
            continue;
        }
        let mut parts = line.split_whitespace();
        let Some(serial) = parts.next() else { continue };
        let Some(state) = parts.next() else { continue };
        let mut props: HashMap<&str, &str> = HashMap::new();
        for part in parts {
            if let Some((key, value)) = part.split_once(':') {
                props.insert(key, value);
            }
        }
        let label = ["model", "product", "device"]
            .iter()
            .find_map(|key| props.get(key))
            .map(|value| value.replace('_', " "))
            .filter(|value| !value.trim().is_empty())
            .unwrap_or_else(|| serial.to_string());
        devices.push(AdbDevice {
            serial: serial.to_string(),
            state: state.to_string(),
            label,
        });
    }
    devices
}

/// A serial we are willing to hand to adb as `-s <serial>`. Arguments are
/// passed as argv (never through a shell), this only stops a serial that
/// adb would read as one of its own flags.
pub fn valid_serial(serial: &str) -> bool {
    !serial.is_empty()
        && serial.len() <= 128
        && !serial.starts_with('-')
        && serial
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | ':' | '-'))
}

/// Where adb may come from, in order. Bundled first so the installed app
/// works with nothing else on the PC; the user's own platform-tools
/// next; PATH last. `explicit` is the Advanced-settings override.
pub fn adb_candidates(
    explicit: Option<&str>,
    exe_dir: Option<&Path>,
    resource_dir: Option<&Path>,
    env: &HashMap<String, String>,
) -> Vec<PathBuf> {
    let exe_name = if cfg!(windows) { "adb.exe" } else { "adb" };
    let mut candidates: Vec<PathBuf> = Vec::new();
    let mut push = |path: PathBuf| {
        if !candidates.contains(&path) {
            candidates.push(path);
        }
    };
    if let Some(explicit) = explicit.map(str::trim).filter(|s| !s.is_empty()) {
        push(PathBuf::from(explicit));
    }
    // Bundled beside the portable exe, or in the installer's resources.
    for base in [exe_dir, resource_dir].into_iter().flatten() {
        push(base.join("adb").join(exe_name));
        push(base.join(exe_name));
    }
    for key in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Some(root) = env.get(key).filter(|s| !s.trim().is_empty()) {
            push(Path::new(root).join("platform-tools").join(exe_name));
        }
    }
    if let Some(local) = env.get("LOCALAPPDATA").filter(|s| !s.trim().is_empty()) {
        push(
            Path::new(local)
                .join("Android")
                .join("Sdk")
                .join("platform-tools")
                .join(exe_name),
        );
    }
    if let Some(path) = env.get("PATH") {
        let separator = if cfg!(windows) { ';' } else { ':' };
        for dir in path.split(separator).filter(|s| !s.trim().is_empty()) {
            push(Path::new(dir).join(exe_name));
        }
    }
    candidates
}

pub fn find_adb(
    explicit: Option<&str>,
    exe_dir: Option<&Path>,
    resource_dir: Option<&Path>,
) -> Option<PathBuf> {
    let env: HashMap<String, String> = std::env::vars().collect();
    adb_candidates(explicit, exe_dir, resource_dir, &env)
        .into_iter()
        .find(|path| path.is_file())
}

fn run_adb(adb: &Path, args: &[&str], timeout: Duration) -> Result<String, String> {
    let mut command = Command::new(adb);
    command
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // No console window flashing over the app for every adb call.
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        command.creation_flags(CREATE_NO_WINDOW);
    }
    let mut child = command
        .spawn()
        .map_err(|e| format!("could not run adb ({}): {e}", adb.display()))?;
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(format!(
                        "adb {} timed out",
                        args.first().copied().unwrap_or("")
                    ));
                }
                std::thread::sleep(Duration::from_millis(25));
            }
            Err(e) => return Err(format!("adb failed: {e}")),
        }
    }
    let output = child
        .wait_with_output()
        .map_err(|e| format!("adb failed: {e}"))?;
    let stdout = String::from_utf8_lossy(&output.stdout).to_string();
    if output.status.success() {
        Ok(stdout)
    } else {
        let stderr = String::from_utf8_lossy(&output.stderr);
        let detail = stderr.trim();
        let detail = if detail.is_empty() {
            stdout.trim()
        } else {
            detail
        };
        Err(if detail.is_empty() {
            format!("adb {} failed", args.join(" "))
        } else {
            detail.lines().next().unwrap_or(detail).to_string()
        })
    }
}

pub fn list_devices(adb: &Path) -> Result<Vec<AdbDevice>, String> {
    let output = run_adb(adb, &["devices", "-l"], ADB_LIST_TIMEOUT)?;
    Ok(parse_adb_devices(&output))
}

/// Serials that already have our reverse mapping, from
/// `adb -s <serial> reverse --list` ("UsbFfs tcp:47110 tcp:47110" lines).
pub fn reverse_is_active(adb: &Path, serial: &str, port: u16) -> bool {
    if !valid_serial(serial) {
        return false;
    }
    let needle = format!("tcp:{port}");
    run_adb(adb, &["-s", serial, "reverse", "--list"], ADB_LIST_TIMEOUT)
        .map(|output| {
            output
                .lines()
                .any(|line| line.split_whitespace().filter(|p| *p == needle).count() >= 2)
        })
        .unwrap_or(false)
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct UsbStart {
    pub serial: String,
    /// The Tele Dock app was opened on the phone.
    pub launched_app: bool,
}

/// One-click USB start: reverse the desktop port into the phone, verify
/// the mapping exists, and open Tele Dock on the phone. The user then
/// taps Connect over USB there; pairing still decides who gets in.
pub fn start_usb(adb: &Path, serial: &str, port: u16) -> Result<UsbStart, String> {
    if !valid_serial(serial) {
        return Err("invalid device".into());
    }
    let mapping = format!("tcp:{port}");
    run_adb(
        adb,
        &["-s", serial, "reverse", &mapping, &mapping],
        ADB_TIMEOUT,
    )?;
    if !reverse_is_active(adb, serial, port) {
        return Err("adb reverse did not take effect".into());
    }
    // Best effort: opening the app is convenience, the reverse mapping
    // above is the connection. A phone that refuses the launch (locked,
    // app missing) still connects when the user opens Tele Dock.
    let launched_app = run_adb(
        adb,
        &["-s", serial, "shell", "am", "start", "-n", ANDROID_ACTIVITY],
        ADB_TIMEOUT,
    )
    .map(|output| !output.contains("Error"))
    .unwrap_or(false);
    Ok(UsbStart {
        serial: serial.to_string(),
        launched_app,
    })
}

pub fn stop_usb(adb: &Path, serial: &str, port: u16) -> Result<(), String> {
    if !valid_serial(serial) {
        return Err("invalid device".into());
    }
    let mapping = format!("tcp:{port}");
    run_adb(
        adb,
        &["-s", serial, "reverse", "--remove", &mapping],
        ADB_TIMEOUT,
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_devices_handles_states_props_and_daemon_chatter() {
        let output = "\
* daemon not running; starting now at tcp:5037
* daemon started successfully
List of devices attached
R5CX123ABC\tdevice usb:1-2 product:panther model:Pixel_7 device:panther transport_id:3
emulator-5554\tdevice product:sdk_gphone64 model:sdk_gphone64_arm64 device:emu64a
ZY22ABCDEF\tunauthorized usb:1-3 transport_id:4
192.168.1.20:5555\toffline

";
        let devices = parse_adb_devices(output);
        assert_eq!(devices.len(), 4);
        assert_eq!(devices[0].label, "Pixel 7");
        assert!(devices[0].is_ready());
        assert_eq!(devices[1].serial, "emulator-5554");
        assert_eq!(devices[2].state, "unauthorized");
        assert!(!devices[2].is_ready());
        assert_eq!(devices[2].label, "ZY22ABCDEF");
        assert_eq!(devices[3].state, "offline");
        assert!(parse_adb_devices("List of devices attached\n\n").is_empty());
    }

    #[test]
    fn serial_validation_rejects_flag_like_values() {
        assert!(valid_serial("R5CX123ABC"));
        assert!(valid_serial("emulator-5554"));
        assert!(valid_serial("192.168.1.20:5555"));
        assert!(!valid_serial(""));
        assert!(!valid_serial("-s"));
        assert!(!valid_serial("a b"));
        assert!(!valid_serial("a;rm"));
        assert!(!valid_serial(&"x".repeat(129)));
    }

    #[test]
    fn adb_search_order_is_override_bundled_sdk_path() {
        let mut env = HashMap::new();
        env.insert("ANDROID_HOME".to_string(), "/sdk".to_string());
        env.insert(
            "PATH".to_string(),
            if cfg!(windows) {
                "C:\\tools".to_string()
            } else {
                "/usr/bin".to_string()
            },
        );
        let candidates = adb_candidates(
            Some("/custom/adb"),
            Some(Path::new("/app")),
            Some(Path::new("/res")),
            &env,
        );
        let names: Vec<String> = candidates
            .iter()
            .map(|p| p.to_string_lossy().replace('\\', "/"))
            .collect();
        assert_eq!(names[0], "/custom/adb");
        assert!(names[1].starts_with("/app/adb/adb"), "{names:?}");
        assert!(names[2].starts_with("/app/adb"), "{names:?}");
        assert!(names[3].starts_with("/res/adb/adb"), "{names:?}");
        let sdk = names
            .iter()
            .position(|n| n.contains("platform-tools"))
            .unwrap();
        let path = names.len() - 1;
        assert!(sdk < path, "SDK before PATH: {names:?}");
        // Empty override is ignored, not treated as a path.
        let none = adb_candidates(Some("  "), None, None, &HashMap::new());
        assert!(none.is_empty());
    }

    #[cfg(unix)]
    #[test]
    fn fake_adb_round_trip_list_reverse_launch_stop() {
        use std::os::unix::fs::PermissionsExt;
        let dir = std::env::temp_dir().join(format!("tele-dock-fake-adb-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let log = dir.join("calls.log");
        let script = dir.join("adb");
        std::fs::write(
            &script,
            format!(
                "#!/bin/sh\necho \"$@\" >> '{}'\ncase \"$*\" in\n  'devices -l') printf 'List of devices attached\\nABC123\\tdevice model:Test_Phone device:test\\n' ;;\n  *'reverse --list') echo 'UsbFfs tcp:47110 tcp:47110' ;;\n  *'am start'*) echo 'Starting: Intent' ;;\nesac\nexit 0\n",
                log.display()
            ),
        )
        .unwrap();
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();

        let devices = list_devices(&script).unwrap();
        assert_eq!(devices.len(), 1);
        assert_eq!(devices[0].label, "Test Phone");

        let started = start_usb(&script, "ABC123", 47110).unwrap();
        assert!(started.launched_app);
        stop_usb(&script, "ABC123", 47110).unwrap();

        let calls = std::fs::read_to_string(&log).unwrap();
        assert!(
            calls.contains("-s ABC123 reverse tcp:47110 tcp:47110"),
            "{calls}"
        );
        assert!(
            calls.contains("shell am start -n com.teledock.app/.MainActivity"),
            "{calls}"
        );
        assert!(calls.contains("reverse --remove tcp:47110"), "{calls}");
        // A flag-like serial never reaches adb.
        assert!(start_usb(&script, "-s", 47110).is_err());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
