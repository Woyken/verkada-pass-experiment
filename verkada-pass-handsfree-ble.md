# Hands-free BLE Unlock (implemented)

This is the working "hold the phone near the reader and the door opens"
behavior, reproduced from the official app. It is **not** NFC and **not** the
iBeacon → HTTP `"nearby"` shortcut.

## What the official app does

`com.verkada.passapp.ble.BleService` keeps a BLE **peripheral** alive:

- Advertises service `FD3A` (plus `A4DD`), connectable, low latency, high TX
  power, no device name.
- Serves a GATT server for `FD3A`:
  - characteristic `2000` — `READ` (phone → reader payload)
  - characteristic `1001` — `WRITE_NO_RESPONSE` (reader → phone request)
- The DML reader is the BLE **central**. At close range it connects to the
  phone, writes `[reader public key 32][reader serial]` to `1001`, then reads
  `2000` and verifies the response locally. The door opens without any HTTP
  call.
- The response is 80 bytes:

```text
[phone X25519 public key 32][auth tag 32][userId UUID 16, big-endian]
```

- `auth tag = HMAC-SHA512/256(readerSerialRawBytes, txKey)` where `txKey` is the
  second half of `crypto_kx_client_session_keys(phonePub, phonePriv, readerPub)`.
- The phone public key must be registered with the backend as
  `BLE_UNLOCK_PUBLIC_KEY_ED25519` so the reader can verify it.

This is why the hands-free behavior only works at ~2 cm: the reader has to
establish a BLE connection, not just see a beacon.

### Why the iBeacon is not used for this

The readers also advertise Verkada's iBeacon (`AC3EF23C-70D8-4773-97AD-B9A566A0FB40`).
The official app uses that only for the "Nearby Doors" UI; a button tap then
calls the normal HTTP unlock with `{"unlockMethod":"nearby"}`. The official app
does **not** auto-unlock from the beacon. An earlier shortcut in this app did
call HTTP automatically on beacon detection; because the request has no
proximity proof, that could open a door from several metres away and was
removed. It is a separate path from hands-free BLE.

## Implementation in `verkada-pass-app`

| File | Purpose |
|---|---|
| `data/BleCrypto.kt` | FD3A/1001/2000 UUIDs, BLE key type, 80-byte payload builder |
| `data/BleKeyStore.kt` | per-user X25519 keypair in `verkada_ble_keys`, encrypted with an Android Keystore AES-GCM key and excluded from backup |
| `data/BleDiagnostics.kt` | last event / payload count, tag `VerkadaBle` |
| `ble/BlePeripheralManager.kt` | GATT server + advertiser + reader write/read handling |
| `ble/BleUnlockService.kt` | foreground `connectedDevice` service, key registration, BT state handling, advertising retry |
| `ble/BlePermissions.kt` | advertise/connect runtime permissions |
| `MainViewModel.kt` | BLE toggle, key status, retry/reset, live status |
| `ui/DoorListScreen.kt` | top-bar Bluetooth status indicator; tapping opens a sheet with the toggle, live service/reader state, key fingerprint, last event, retry/reset |

### Service behavior

1. Starts on login/app open when the toggle is on and permissions are granted.
2. Registers the BLE public key with
   `POST https://vcerberus.command.verkada.com/{organizationId}/keys`
   (dedup via `GET` + fingerprint), key type
   `BLE_UNLOCK_PUBLIC_KEY_ED25519`.
3. Opens the GATT server and adds FD3A immediately (no Generic Attribute
   pre-registration, which only delays FD3A and makes an early cached reader
   connection find an empty database).
4. Advertises FD3A + A4DD.
5. Serves `1001` writes and `2000` reads. If a reader connects before FD3A is
   ready, the connection is cancelled so it reconnects and rediscovers the now
   complete service.
6. Runs as a foreground service (`connectedDevice`) and survives the app being
   backgrounded or swiped away.

## Live result

Confirmed on a Pixel 9 Pro against a DML reader (2026-12-14): the reader
`14:13:0B:C0:3F:50` connected to the phone's FD3A server, wrote its public key
and serial to `1001`, read the 80-byte payload from `2000`, and opened the
door. The official Verkada Pass app was disabled for the test, so the unlock
came from this app. Key registration showed `BLE key already registered`.

Observed service log from the test build (the final write/read was confirmed by
the door opening; the APDU log was not archived because adb disconnected):

```text
15:05:51 BLE key already registered (123086ce34e2)
15:05:51 Starting BLE peripheral (key 123086ce34e2)
15:05:51 Reader 14:13:0B:C0:3F:50 CONNECTED (fd3aReady=false)
15:05:51 GATT server ready (FD3A)
15:05:51 Cancelling early reader connection ... so it rediscovers FD3A
15:05:51 BLE advertising started (FD3A + A4DD)
```

Useful diagnostics:

```powershell
adb logcat -s VerkadaBle
adb shell run-as com.woyken.verkadapass cat shared_prefs/verkada_ble_diagnostics.xml
adb shell dumpsys bluetooth_manager | Select-String "GATT|Advertis|FD3A"
```

The top-bar Bluetooth indicator shows whether the service is active (dot and
primary tint) or off/inactive (muted, slashed icon). Tapping it opens a sheet
with the on/off switch, service/advertising/GATT/reader state, key fingerprint
and registration status, unlock count, last event, registration retry, and
key reset.

Hands-free is **off by default**: a one-time preference migration resets
`ble_enabled` to `false` on fresh installs and after an app update (so an
older build that had it enabled does not keep advertising after the update).
After that, the user's choice is respected across launches.

## Android requirements

- `BLUETOOTH_ADVERTISE` + `BLUETOOTH_CONNECT` runtime permissions (Android 12+),
  legacy `BLUETOOTH`/`BLUETOOTH_ADMIN` below 12.
- `FOREGROUND_SERVICE_CONNECTED_DEVICE` and `foregroundServiceType="connectedDevice"`.
- `POST_NOTIFICATIONS` for the ongoing notification on Android 13+.
- Start the service from the visible app; `START_STICKY` keeps it alive after
  that. A force-stop or app hibernation removes it until the app is opened.

## Coexistence with the official app

Both apps advertise FD3A. The official app also registers NFC AID
`A0000002471001`; this app no longer registers the NFC AID. For BLE, the reader
can connect to whichever app is hosting the FD3A GATT server. For a clean test
(or if you want this app to be the hands-free client), disable the official app:

```powershell
adb shell pm disable-user --user 0 com.verkada.VerkadaPass
# re-enable:
adb shell pm enable com.verkada.VerkadaPass
```
