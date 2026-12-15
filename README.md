# verkada-pass-experiment

Research notes and a small uv-based test client for authorized Verkada Pass login, remote unlock, and BLE central/peripheral experiments.

This repo intentionally excludes proprietary APK files, decompiled app output, and cloned third-party repos.

---

## Android App

A clean third-party Android app (`verkada-pass-app/`) that reproduces the Verkada Pass login flow and door unlock.

**[⬇ Download latest APK](https://github.com/Woyken/verkada-pass-experiment/releases/latest)**  
*(Built automatically by GitHub Actions on every change)*

### Features
- Magic-link login (paste the URL from your email)
- Session persistence — skip login on next launch
- Door list with one-tap unlock
- **Hands-free BLE unlock** — hold the phone ~2 cm from the reader; the app advertises FD3A and serves the unlock GATT exchange in a background service
- **Building & floor groups + nearby doors** — every door list groups doors under their building and floor (names from Verkada app-init); starred locations come first, visited locations follow in recency order, then the rest alphabetically, and a live nearby icon appears left of Unlock while that door's iBeacon is in range
- **Home screen widget** — 1×1 widget per door, tap to unlock
- **Quick Settings tiles** — up to 4 tiles, each assigned to a door

### Setup
1. Install the APK from the release link above
2. Open the app → enter your work email → wait for the magic-link email
3. Copy the full magic-link URL and paste it into the app
4. Doors load automatically; the first time, an explainer shows how nearby doors look and asks before Android's nearby-devices/location permission. If declined, nearby stays off (with a disabled nearby icon left of the Bluetooth icon) and can be enabled later from that icon or **Enable nearby** in the Bluetooth sheet
5. Tap the Bluetooth indicator in the top bar, enable **Hands-free unlock**, and grant the Bluetooth advertise/connect permission; hold the phone ~2 cm from the reader (off by default)

### Widget & Tiles
- **Widget**: long-press home screen → Widgets → Verkada Pass → pick a door during setup
- **Quick Tiles**: pull down notification shade → edit tiles → add "Door Tile 1–4"; tap an unassigned tile to pick a door, or use Account → Quick Settings Tiles inside the app

---

## Python Test Client

See [`verkada-pass-test-client/README.md`](verkada-pass-test-client/README.md).

## Research Notes

- [`verkada-pass-handsfree-ble.md`](verkada-pass-handsfree-ble.md) — working hands-free BLE unlock (FD3A GATT peripheral), live-confirmed
- [`verkada-pass-bluetooth.md`](verkada-pass-bluetooth.md) — BLE unlock reverse-engineering notes (central/peripheral, key registration, live evidence)
- [`verkada-pass-ble-protocol-deep-dive.md`](verkada-pass-ble-protocol-deep-dive.md) — protocol/crypto deep dive from the decompiled APK
- [`verkada-pass-ble-flow-diagram.md`](verkada-pass-ble-flow-diagram.md) — BLE flow diagrams
- [`verkada-pass-nfc.md`](verkada-pass-nfc.md) — NFC HCE protocol and the evidence for why it was dropped (**documentation only; not implemented**)
- [`verkada-pass-auth-and-login.md`](verkada-pass-auth-and-login.md) — magic-link login and auth headers
- [`verkada-pass-door-access-api.md`](verkada-pass-door-access-api.md) — door list and remote unlock API
- [`verkada-pass-findings-index.md`](verkada-pass-findings-index.md) — findings index and remaining gaps
- [`verkada-external-references.md`](verkada-external-references.md) — external Verkada projects reviewed
