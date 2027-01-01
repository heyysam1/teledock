# tele-dock-core

Shared Rust crate behind the Tele Dock desktop app: wire protocol,
pairing, Noise sessions, settings and storage, the keyboard
receiver, the transport abstraction (TCP and Bluetooth RFCOMM), and
the Windows text-injection and Bluetooth listener code.

```sh
cargo test
```

The Kotlin Android app implements the same protocol; both sides are
checked against `../tests/cross_impl_vectors.json`.
