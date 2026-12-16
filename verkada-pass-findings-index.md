# Verkada Pass Reverse-Engineering Findings

This folder contains the implementation-focused findings from reversing `com.verkada.VerkadaPass` version `3.5.6`.

## Documents

- [verkada-pass-auth-and-login.md](verkada-pass-auth-and-login.md) - magic-link login flow, credential storage, auth headers, shard behavior
- [verkada-pass-door-access-api.md](verkada-pass-door-access-api.md) - door list and remote unlock API contract
- [verkada-pass-bluetooth.md](verkada-pass-bluetooth.md) - Bluetooth unlock architecture, permissions, BLE handshake details
- [verkada-pass-handsfree-ble.md](verkada-pass-handsfree-ble.md) - working hands-free BLE peripheral (FD3A GATT) implementation and live result
- [verkada-pass-nfc.md](verkada-pass-nfc.md) - NFC HCE reverse engineering (documentation only; not implemented because the tested org has Mobile NFC disabled)
- [verkada-external-references.md](verkada-external-references.md) - what the external Verkada projects confirmed and what was not relevant to Pass

## Recommended path for a widget app

Implement the **remote unlock** path first:

1. Request a magic link.
2. Redeem the magic link and persist `organizationId`, `userId`, `userToken`, and `userShard`.
3. Fetch unlockables.
4. Let the user pin one or more doors.
5. Call the remote unlock endpoint from the widget action.

Bluetooth and NFC unlock were investigated as separate follow-ups. The working
feature is hands-free BLE: the phone advertises FD3A and serves the GATT unlock
exchange. NFC is documented under `verkada-pass-nfc.md` but not implemented,
because the tested org has Mobile NFC disabled and the reader never polls NFC.

## Remaining gaps

- The exact live redirect chain from `https://access.command.verkada.com/pass-app/magic-link?...` into the app deep link was not captured.
- The BLE central reader-serial-to-user mapping source was not fully proven.
- NFC unlock is understood end-to-end from static analysis (confirmed unchanged in 3.5.15 and 3.6.3); the X25519/HMAC vectors are verified against libsodium. Live testing at the tested site showed the reader never polls NFC because Command has `mobile-nfc-enabled=false` and the user has `MOBILE-NFC=false`; the official app's unlock there is Bluetooth. NFC was therefore removed from the app and remains documentation only. Hands-free BLE is implemented and live-confirmed.

Live captures and sessions now exist for hands-free BLE and for the NFC evaluation (the latter showed NFC is disabled for the tested org).
