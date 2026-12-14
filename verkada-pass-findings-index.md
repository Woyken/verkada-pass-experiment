# Verkada Pass Reverse-Engineering Findings

This folder contains the implementation-focused findings from reversing `com.verkada.VerkadaPass` version `3.5.6`.

## Documents

- [verkada-pass-auth-and-login.md](verkada-pass-auth-and-login.md) - magic-link login flow, credential storage, auth headers, shard behavior
- [verkada-pass-door-access-api.md](verkada-pass-door-access-api.md) - door list and remote unlock API contract
- [verkada-pass-bluetooth.md](verkada-pass-bluetooth.md) - Bluetooth unlock architecture, permissions, BLE handshake details
- [verkada-pass-handsfree-ble.md](verkada-pass-handsfree-ble.md) - working hands-free BLE peripheral (FD3A GATT) implementation and live result
- [verkada-pass-nfc.md](verkada-pass-nfc.md) - NFC HCE unlock: AID, APDU state machine, X25519/HMAC crypto, key registration
- [verkada-external-references.md](verkada-external-references.md) - what the external Verkada projects confirmed and what was not relevant to Pass

## Recommended path for a widget app

Implement the **remote unlock** path first:

1. Request a magic link.
2. Redeem the magic link and persist `organizationId`, `userId`, `userToken`, and `userShard`.
3. Fetch unlockables.
4. Let the user pin one or more doors.
5. Call the remote unlock endpoint from the widget action.

Bluetooth and NFC unlock are implemented as separate follow-ups. NFC is the
lowest-effort proximity path: it needs only an HCE service and a backend key
registration, with no foreground BLE service or scanning.

## Remaining gaps

- The exact live redirect chain from `https://access.command.verkada.com/pass-app/magic-link?...` into the app deep link was not captured.
- The BLE central reader-serial-to-user mapping source was not fully proven.
- NFC unlock is understood end-to-end from static analysis (confirmed unchanged in 3.5.15 and 3.6.3) and crypto is verified against libsodium. Live testing on the tested site showed the reader never polls NFC because Command has `mobile-nfc-enabled=false` and the user has `MOBILE-NFC=false`; the official app's unlock there is Bluetooth. NFC requires enabling Mobile NFC in Command (org, user and door) before a live tap can succeed.

Those gaps likely require a live capture with a real session.
