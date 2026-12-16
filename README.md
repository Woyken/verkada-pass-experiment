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
- **Paired hands-free BLE unlock** — off by default. Turn it on from the sensor icon, then pair specific doors from the prompt after a successful tap Unlock. Android holds a filtered `PendingIntent` BLE scan for those paired readers; a short-lived JobScheduler job advertises FD3A and serves the unlock GATT exchange only while a paired reader iBeacon is nearby, then stops. Hold the phone ~2 cm from the paired reader to unlock. An active indicator shows when hands-free is armed or connected.
- **Building & floor groups + nearby doors** — every door list groups doors under their building and floor (names from Verkada app-init); starred locations come first, visited locations follow in recency order, then the rest alphabetically, and a live nearby icon appears left of Unlock while that door's iBeacon is in range. Nearby Doors is off by default and uses passive scanning on Android 16 QPR2+.
- **Home screen widget** — 1×1 widget per door, tap to unlock
- **Quick Settings tiles** — up to 4 tiles, each assigned to a door

### Setup
1. Install the APK from the release link above
2. Open the app → enter your work email → wait for the magic-link email
3. Copy the full magic-link URL and paste it into the app
4. Doors load automatically. Nearby doors and paired hands-free are both **off by default**. Tap the disabled nearby icon in the top bar (left of the hands-free sensor icon) to read its intro and turn it on; Android will then ask for Nearby devices and location permission. Nearby can also be toggled in the hands-free sheet.
5. Tap the disabled sensor icon in the top bar to read the paired hands-free intro and turn it on; grant Nearby devices + location permission when asked. Then tap **Unlock** on a door once and choose **Pair this door** — after that, holding the phone ~2 cm from that paired reader unlocks hands-free without opening the app. The hands-free sheet shows paired doors, live status and allows removing pairings or turning the feature off.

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
