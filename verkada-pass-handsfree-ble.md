# Hands-free BLE Unlock (implemented)

This is the working "hold the phone near the reader and the door opens"
behavior, reproduced from the official app. It is **not** NFC and **not** the
iBeacon â†’ HTTP `"nearby"` shortcut.

## What the official app does

`com.verkada.passapp.ble.BleService` keeps a BLE **peripheral** alive:

- Advertises service `FD3A` (plus `A4DD`), connectable, low latency, high TX
  power, no device name.
- Serves a GATT server for `FD3A`:
  - characteristic `2000` â€” `READ` (phone â†’ reader payload)
  - characteristic `1001` â€” `WRITE_NO_RESPONSE` (reader â†’ phone request)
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

## CDM presence experiment (negative result, 2026-12-16)

We tried using Android's **CompanionDeviceManager (CDM)** presence callbacks to
arm FD3A only while a paired door reader was nearby, instead of running an
always-on advertising service:

- User confirmed CDM pairing for A/B doors; Android created associations with
  the reader iBeacon MAC addresses and bound `DoorCompanionService` on
  `appeared` / `disappeared`.
- The callback worked while the paired address was current: `appeared` made the
  app start `BleUnlockService` (FD3A advertising + GATT), and `disappeared`
  stopped it.
- **But CDM presence is based on scanning for one fixed Bluetooth address.**
  Verkada DML reader iBeacons rotate/change their advertised address. Evidence
  from consecutive days, same reader serials (major/minor):
  - `DMLX-PHHJ-EX9L` (A door): paired under `05:2C:C3:9E:43:20` on Dec 15,
    then `37:BE:A0:3C:7D:A7` on Dec 16.
  - `DMLD-HT99-NT7H` (B door): paired under `09:50:D1:49:43:9F` on Dec 15,
    then `18:E9:57:9D:E1:86` on Dec 16.
- After the address changed, Android kept scanning for the old MAC, so
  `appeared` never fired again and the phone never started advertising FD3A.
  Moving out of range and back did not help with the stale address.
- Android's documented workaround for rotating BLE addresses is a Resolvable
  Private Address (RPA) plus bonding so the OS can resolve the address. These
  reader iBeacons are non-bondable / not using a bonded RPA, so CDM cannot be
  made reliable here.

**Conclusion: CDM presence is not viable for Verkada reader-triggered
hands-free unlock.** The CDM pairing code was an experiment only and should not
be relied on for presence detection. Secondary issue found during the same
test: in-memory presence state is lost on force-stop; after reopening while the
reader is already present, Android does not replay `appeared`.

### Implemented replacement: system PendingIntent scan + JobScheduler (2026-12-16)

CDM was removed and replaced with:

- **Local pairing only** — `PairedDoor` stores door ID/name/reader serial. The
  "Pair this door" action no longer creates a CDM association or shows an
  Android pairing dialog.
- **System-held filtered scan** — `PairedScanManager` registers
  `BluetoothLeScanner.startScan(filters, settings, PendingIntent)` with one
  filter per paired door, matching Verkada iBeacon UUID + major/minor (never
  MAC). `PairedBeaconReceiver` receives results when the app process is dead.
- **Short-lived background job** — `PairedHandsFreeJobService` (JobScheduler)
  starts the FD3A peripheral/GATT advertiser, refreshes paired-reader presence
  from incoming scan results, and stops after ~30 s with no paired beacon. No
  foreground-service launch is attempted from the background.
- **Presence persistence** — `DoorPresence` stores per-door `last_seen` wall
  timestamps in SharedPreferences (`verkada_paired_presence`) with a 30 s TTL,
  fixing the in-memory presence loss after force-stop/reopen.

Live validation on the Pixel 9 Pro (Android 17, build 1.0.120):

- PendingIntent scan registered with 2 filters (`passive=true`, QPR2 passive
  scan via reflection).
- Real A-door beacon was delivered to `PairedBeaconReceiver`:
  `Paired reader beacon seen: A door (rssi=-96)` followed by refreshes.
- `PairedHandsFreeJobService` ran, started the BLE peripheral, advertised FD3A
  and served GATT while the beacon was present.
- After 30 s without a beacon refresh, the job stopped the BLE peripheral and
  exited; the PendingIntent scan remains registered for the next visit.
- Requires `BLUETOOTH_SCAN` + location permission on current Android (iBeacon
  adverts are filtered if `neverForLocation` is set, so location cannot be
  removed while scanning iBeacons).
- The PendingIntent scan does not survive force-stop or reboot; `MainViewModel`
  re-registers it (`PairedScanManager.sync`) on app setup/resume. The JobScheduler
  registration is kept in sync whenever pairing/enable state changes.

Remaining alternative (not used): always-on FD3A advertising foreground service;
reliable and needs only `BLUETOOTH_ADVERTISE` + `BLUETOOTH_CONNECT`, but keeps a
persistent service/notification and was explicitly rejected in favor of waking
only near paired readers.

## Android requirements

- `BLUETOOTH_ADVERTISE` + `BLUETOOTH_CONNECT` (FD3A advertising + GATT server).
- `BLUETOOTH_SCAN` + `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION` for the
  system-held paired-beacon PendingIntent scan.
- `FOREGROUND_SERVICE` remains for the existing widget/QSTile unlock services;
  paired hands-free itself runs via a short-lived JobScheduler job, not a
  foreground service.
- CDM permissions/service and `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` were
  removed.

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
