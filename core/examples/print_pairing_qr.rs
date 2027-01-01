//! Print a real pairing QR payload JSON (fresh identity + offer).
use tele_dock_core::{DesktopServer, Store, DEFAULT_PORT};

fn main() {
    let dir = std::env::temp_dir().join(format!("tele-dock-qr-{}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("temp dir");
    let store = Store::load(&dir.join("store.json"), "DESKTOP-PC").expect("store");
    let host = std::env::args()
        .nth(1)
        .unwrap_or_else(|| "192.168.1.10".into());
    let server = DesktopServer::bind(&format!("127.0.0.1:{DEFAULT_PORT}"), store)
        .or_else(|_| {
            let store = Store::load(&dir.join("store.json"), "DESKTOP-PC").expect("store");
            DesktopServer::bind("127.0.0.1:0", store)
        })
        .expect("bind");
    let qr = server.start_pairing(&host);
    println!("{}", qr.to_json());
}
