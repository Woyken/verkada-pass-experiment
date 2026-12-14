# Verkada Pass NFC Unlock

Reverse-engineered from `com.verkada.VerkadaPass` **3.5.6** and implemented in
[`verkada-pass-app`](verkada-pass-app/).

The wire protocol was re-checked against **3.5.15** and **3.6.3** (current
release at the time of writing): AID, APDU framing, INS/CLA rules, response byte
layouts, status words, crypto, key storage, key type, fingerprint and the
registration payload are unchanged. 3.6.x only added app-side permission gates
and refactored package names.

## Summary

The official app does **not** read an NFC tag. It emulates a contactless card
with Android **Host Card Emulation (HCE)**. The Verkada reader is the NFC
reader: it selects the app's AID, authenticates the phone with a static-static
X25519 handshake, asks for the user id, and opens the door locally.

```
Phone (HCE)                                      Reader
    |  <----------- SELECT AID A0000002471001 -------- |
    |  ---------------- 91 00 ------------------------> |
    |  <--- INS AA: [reader pubkey 32][reader serial] - |
    |  ---- [auth tag 32][phone pubkey 32] 91 00 -----> |  reader verifies tag
    |                                                   |  against keys synced
    |  <---------- INS 55: request user id ------------ |  from Verkada backend
    |  ------- AES(user id) 91 00 --------------------> |
    |  <---------- INS E0: end transaction ------------ |
    |  ---------------- 91 00 ------------------------> |  door opens
```

The backend only distributes the phone's public key; the reader performs the
actual verification offline. Therefore the **key registration step is
mandatory**: without it the reader sees a phone key it does not know and
rejects the tap.

## Manifest and AID

Official app (`AndroidManifest.xml` + `res/xml/apdu_service.xml`):

```xml
<uses-permission android:name="android.permission.NFC" />

<service
    android:name="com.verkada.passapp.nfc.PassNfcCardService"
    android:permission="android.permission.BIND_NFC_SERVICE"
    android:exported="true">
    <intent-filter>
        <action android:name="android.nfc.cardemulation.action.HOST_APDU_SERVICE" />
    </intent-filter>
    <meta-data
        android:name="android.nfc.cardemulation.host_apdu_service"
        android:resource="@xml/apdu_service" />
</service>
```

```xml
<host-apdu-service
    android:description="@string/apdu_service_description"
    android:requireDeviceUnlock="false"
    android:requireDeviceScreenOn="false">
    <aid-group android:category="other">
        <aid-filter android:name="A0000002471001" />
    </aid-group>
</host-apdu-service>
```

This app implements `com.woyken.verkadapass.nfc.VerkadaNfcService` with the
same AID and the same `other` category. The HCE component is declared disabled
in the manifest and enabled when the in-app NFC toggle is on, so the app can be
turned off without uninstalling it.

## APDU protocol

The parser (`ih.b.o`) accepts short APDUs:

```
[CLA][INS][P1][P2][Lc][data...]
```

`INS 0x55` never carries data (the app ignores `Lc` for it). Everything else is
`Lc` bytes starting at offset 5. Only these instructions exist:

| INS | Name | State | Data | Response |
|---|---|---|---|---|
| `0xA4` | SELECT | IDLE | AID `A0 00 00 02 47 10 01` | `91 00` |
| `0xAA` | Authenticate | AID_VERIFIED | `[reader pubkey 32][reader serial UTF-8]` | `[auth tag 32][phone pubkey 32] 91 00` |
| `0x55` | Request user id | AUTHENTICATED | empty | `[AES(user id)] 91 00` |
| `0xE0` | End transaction | USER_ID_SHARED | `[status byte]` | `91 00` |

State machine, reproduced from `hp.j`, `hp.i`, `aa.i`, `aa.m`:

- **IDLE**: `CLA` must be `0x00`; `INS` must be `0xA4`; the AID must match.
- **AID_VERIFIED**: `INS` must be `0xAA`; data must be at least 32 bytes.
- **AUTHENTICATED**: `CLA` must be `0x80` or `0x81`; `INS` must be `0x55`.
- **USER_ID_SHARED**: `CLA` must be `0x80` or `0x81`; `INS` must be `0xE0`.

### Lock screen / fast unlock

`CLA` encodes whether the reader expects the phone to answer on the lock screen:

- `0x80` = fast unlock enabled. The app answers even when the keyguard is up.
- `0x81` = fast unlock off. If the phone is locked the official app refuses and
  posts a "phone unlock request" notification. The reader must be retried after
  unlocking.
- `0x00` = regular class used for SELECT (and tolerated for auth when unlocked).

This is driven by the org config `mobileNfcFastUnlockEnabled`; the phone does not
choose it.

### Error status words

| SW | Meaning |
|---|---|
| `91 01` | malformed cannot parse / service not ready |
| `91 02` | AID mismatch |
| `91 03` | invalid INS for the current state |
| `91 04` | invalid CLA, or device locked for this CLA |
| `91 06` | could not load/generate the phone keypair |

## Cryptography

The official implementation uses libsodium through JNA:

- Keypair: `crypto_kx_keypair` → X25519 (32-byte public, 32-byte private).
- Session keys: `crypto_kx_client_session_keys(rx, tx, phonePk, phoneSk, readerPk)`:
  `BLAKE2b-512(X25519(phoneSk, readerPk) || phonePk || readerPk)`,
  `rx = digest[0..32]`, `tx = digest[32..64]`.
- Auth tag: `crypto_auth(readerSerialBytes, tx)` = HMAC-SHA512-256 (first 32
  bytes of HMAC-SHA512), keyed with `tx`.
- User id: `AES/CBC/PKCS5Padding`, key = `tx[0..16]`, IV = 16 zero bytes,
  plaintext = the user id string as UTF-8.

The reader serial used for the HMAC is the raw byte slice after the 32-byte
reader public key, exactly as received (not decoded/normalised). The phone's
public key is returned in the clear so the reader can look it up in its key
registry.

A known-answer test against PyNaCl/libusodium is in
`app/src/test/java/com/woyken/verkadapass/data/NfcCryptoTest.kt`
(`./gradlew testDebugUnitTest`).

## Key registration

The keypair is stored locally per user:

- Official: `EncryptedSharedPreferences` file `nfc_encryption_keys_<userId>`,
  entries named `ble_encryption_public_key` / `ble_encryption_private_key`.
- This app: private `SharedPreferences` file `verkada_nfc_keys`, entry
  `nfc_key_<userId>` = `publicHex:privateHex`.

Registration payload (`RegisterPublicNfcKeyRequest`):

```text
POST https://vcerberus.command.verkada.com/{organizationId}/keys
X-Verkada-Auth: <userToken>
X-Verkada-Organization-Id: <organizationId>
X-Verkada-User-Id: <userId>

{
  "publicKey": "<lowercase hex, 64 chars>",
  "platform": "ANDROID",
  "version": "<Build.VERSION.RELEASE>",
  "make": "<Build.MANUFACTURER>",
  "model": "<Build.MODEL>",
  "name": "<Build.MODEL>",
  "keyType": "ANDROID_NFC_PUBLIC_KEY_ED25519"
}
```

Before registering, the app calls `GET /{organizationId}/keys` and skips the
POST when an entry with the same `fingerprint` and `keyType` already exists.
Fingerprint = `hex(SHA-256(lowercaseHexPublicKeyString))`.

The reader receives registered keys from the Verkada backend, so a new key can
take a few seconds (or a reader sync cycle) before a tap is accepted.

The official app auto-registers when
`user.nfcAccessAllowed && (org.mobileNfcUnlockEnabled || org.mobileNfcFastUnlockEnabled)`
(no expiry, no retry loop; the next launch retries). This app attempts
registration whenever the in-app NFC toggle is on and shows the server response
plus the org/user flags it could read, which makes a disabled org easy to spot.

### Security notes

- The official app keeps the X25519 private key in `EncryptedSharedPreferences`
  with an Android Keystore master key. This app uses a private preference file
  and **excludes it from cloud backup and device transfer**
  (`backup_rules.xml` / `data_extraction_rules.xml`): the NFC key is a device
  credential and must not be cloned to another phone. A restored install
  generates and registers a fresh keypair.
- The protocol has no phone-side nonce or replay counter; the HMAC covers the
  reader serial and the reader public key is static per tap. That is the
  official design — freshness is the reader's responsibility.
- No NFC telemetry is sent after a tap. The reader/cloud is the only party that
  learns about it (the official app only vibrates/notifies locally).

## Implementation map

| File | Purpose |
|---|---|
| `data/NfcCrypto.kt` | X25519, `crypto_kx` session keys, `crypto_auth`, AES user id, fingerprint |
| `data/NfcKeyStore.kt` | per-user keypair persistence + registration marker |
| `data/NfcDiagnostics.kt` | last tap result persisted for the UI (and `adb logcat -s VerkadaNfc`) |
| `nfc/VerkadaNfcService.kt` | HCE state machine (AID, AA/55/E0 handlers, lock screen rule) |
| `data/VerkadaApi.kt` | `GET`/`POST /{organizationId}/keys`, fingerprint check |
| `MainViewModel.kt` | NFC toggle, key setup/registration, diagnostics polling |
| `ui/DoorListScreen.kt` | "NFC unlock" card with key status and last tap |
| `res/xml/apdu_service.xml` | HCE AID declaration |
| `AndroidManifest.xml` | `NFC` permission + `HOST_APDU_SERVICE` component |

## Live test

**Prerequisite:** Mobile NFC must be enabled in Verkada Command for the
organization (Admin → Feature Manager → Mobile NFC), for the user's access
profile, and for the door. If `mobile-nfc-enabled=false` or the user's
`MOBILE-NFC=false`, the reader does not poll NFC for mobile credentials and no
HCE app can complete a tap (verified live, see below).

1. Install the new APK and log in.
2. Open the door list. The **NFC unlock** card should read
   `Ready — unlock your phone and tap the reader` and show a key fingerprint.
   It shows a neutral note when Command reports Mobile NFC disabled. If it says
   `NFC key registration failed`, read the message: the backend rejected the key
   or the session expired.
3. Turn system NFC on.
4. If the official Verkada Pass app is installed on the same phone, both apps
   register AID `A0000002471001` in the "other" category. Android has no
   persistent default for "other" AIDs: it shows a one-shot chooser, and the
   next tap asks again. While this app's activity is on screen it calls
   `CardEmulation.setPreferredService(...)`, which wins the tap. For a reliable
   tap with the app in the background, disable or uninstall the official app:

   ```powershell
   adb shell pm disable-user --user 0 com.verkada.VerkadaPass
   # or: adb shell am force-stop com.verkada.VerkadaPass
   ```
5. Unlock the phone and turn the screen on (HCE is not routed with the screen
   off on most OEM builds, even with `requireDeviceScreenOn="false"`).
   Hold the top of the phone against the reader.
6. The card shows `Last tap · N total` with either:
   - `UNLOCK OK: serial=…, reader=AD34, status=0x00, userId=…` — reader opened
     the door.
   - `TAP FAILED: … (verify auth tag error)` — reader does not know this key yet
     (wait for backend/reader sync, or tap again), or the org/user NFC permission
     is off.
   - No new event at all — APDUs never reached this app (wrong default app, NFC
     off, app disabled, or phone locked with fast unlock off).

Useful adb commands:

```powershell
# App-side APDU log (also persisted in the NFC card in the UI)
adb logcat -s VerkadaNfc

# Did Android register our AID at all?
adb shell dumpsys nfc | Select-String "AID cache|A0000002471001|default service|Bound HCE|mIsSecureNfcEnabled"

# Is the app force-stopped / hibernated?
adb shell dumpsys package com.woyken.verkadapass | Select-String "stopped=|enabled="
```

`dumpsys nfc` should list `A0000002471001` under the AID cache with
`com.woyken.verkadapass/.nfc.VerkadaNfcService` as the default service. If the
official app is also listed and no default is chosen, the tap shows a chooser
instead of reaching either app.

### Live result at the tested site (2026-12-14)

The implementation was tested on a Pixel 9 Pro against the org's DML readers
(A/B doors). Result: **no NFC frames reached either app**, and the official app's
unlock was Bluetooth, not NFC. Evidence:

- `A0000002471001` was registered and `*DEFAULT*` for both apps, the HCE service
  was created and `mIsObserveModeEnabled=false` while our app was foreground.
- Tapping produced **zero** `HostEmulationManager` / APDU / polling events.
- The official app unlocked the door while the logs showed a BLE connection to
  the reader `14:13:0B:C0:3F:50`; with Bluetooth disabled the official app could
  not unlock.
- Command config at the time: `mobile-nfc-enabled=false`,
  `ble-unlock-enabled=true`, `user-auto-ble-unlock-enabled=true`; the user's
  access profile: `MOBILE-NFC=false`, `BLUETOOTH=true`.

So the app-side protocol/crypto is correct, but the reader never polls NFC
because Mobile NFC is disabled for that org/user. Enabling Mobile NFC in Command
(plus the per-door NFC Unlock setting) is required before a live NFC tap can
succeed. Bluetooth unlock continues to work through the official app.

### Pixel / Google Wallet Observe Mode

On Android 15/16 with Google Wallet as the payment app, the phone enters **NFC
Observe Mode** whenever no payment/NFC app is in front. In that state the reader
field is not routed to HCE at all, even when the AID is registered. Our app
clears it with `NfcAdapter.setObserveModeEnabled(false)` while its activity is
resumed; Wallet re-enables it when the app backgrounds. Practical consequence:
a tap test must be done with this app on screen, or with the official app
removed and Observe Mode cleared by another means. This is phone-side behavior,
independent of Verkada.

## Android/OEM notes

- HCE works without a foreground activity; the service is started by the NFC
  stack when the reader selects the AID. The app must have been launched at
  least once after install so the toggle can enable the component.
- `requireDeviceUnlock=false` / `requireDeviceScreenOn=false` let the service
  answer while locked, but the reader's CLA decides whether that is allowed.
- Some OEMs only poll for "other" AIDs with the screen on. If nothing happens
  with the screen off, turn the screen on and retry.
- On Android 10–16 there is **no** persistent "default app for other AIDs"
  setting. When two apps register the same `other` AID, a chooser appears and the
  choice applies to the next tap only. `setPreferredService()` from a resumed
  activity overrides the conflict; otherwise disable the other app.
- The official app's BLE service can keep the reader connected over Bluetooth;
  that does not block NFC, but for a clean NFC-only test you can force-stop the
  official app.

## Differences from BLE unlock

| | BLE (peripheral mode) | NFC (HCE) |
|---|---|---|
| Transport | GATT FD3A + chars 1001/2000 | ISO-DEP APDUs, AID `A0000002471001` |
| Response layout | `[phonePk][tag][userId 16]` | `[tag][phonePk]`, then AES(userId) |
| Key type | `BLE_UNLOCK_PUBLIC_KEY_ED25519` | `ANDROID_NFC_PUBLIC_KEY_ED25519` |
| Key storage name | `ble_encryption_keys_<userId>` | `nfc_encryption_keys_<userId>` |
| Crypto | X25519 + BLAKE2b + HMAC-SHA512/256 | identical |

The keypairs are separate: registering the BLE key does not enable NFC, and vice
versa.
