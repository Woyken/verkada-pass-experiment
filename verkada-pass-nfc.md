# Verkada Pass NFC Unlock

> **Documentation only — NFC support is not included in the app.**
>
> This document records the reverse-engineered NFC HCE protocol and the evidence
> gathered while it was being evaluated. The implementation was removed from
> `verkada-pass-app` because the tested organization has Mobile NFC disabled and
> the reader does not poll NFC for mobile credentials:
>
> - Command org config: `mobile-nfc-enabled=false` (BLE unlock is
>   `ble-unlock-enabled=true`).
> - User access profile: `MOBILE-NFC=false`, `BLUETOOTH=true`.
> - Live tap test with a correct HCE service (AID registered, preferred service
>   set, Observe Mode cleared): **zero** `HostEmulationManager`/APDU/polling
>   events. The reader never started an NFC exchange.
> - The official Verkada Pass app's successful unlock at the same site was
>   Bluetooth (LE connection to the reader; with Bluetooth disabled it could not
>   unlock). It does not answer NFC there either.
>
> The working feature on this site is
> [hands-free BLE unlock](verkada-pass-handsfree-ble.md). The protocol below is
> retained as evidence and would be usable if Mobile NFC were enabled for the
> org, user, and door.

Reverse-engineered from `com.verkada.VerkadaPass` **3.5.6**. The wire protocol
was re-checked against **3.5.15** and **3.6.3** (current release at the time of
writing): AID, APDU framing, INS/CLA rules, response byte layouts, status words,
crypto, key storage, key type, fingerprint and the registration payload are
unchanged. 3.6.x only added app-side permission gates and refactored package
names.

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

The removed third-party implementation mirrored this with a `VerkadaNfcService`
using the same AID and `other` category. It is no longer part of the app; the
manifest and `res/xml/apdu_service.xml` were deleted.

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

The X25519/session-key/HMAC primitives were verified against libsodium with the
shared tests in `app/src/test/java/com/woyken/verkadapass/data/X25519CryptoTest.kt`.
The NFC-specific AES user-id step is documented above but was removed with the
NFC implementation, so it is not covered by the current test suite.

## Key registration

The keypair is stored locally per user:

- Official: `EncryptedSharedPreferences` file `nfc_encryption_keys_<userId>`,
  entries named `ble_encryption_public_key` / `ble_encryption_private_key`.
- Removed third-party implementation: private `SharedPreferences` file
  `verkada_nfc_keys`, entry `nfc_key_<userId>` = `publicHex:privateHex`.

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
(no expiry, no retry loop; the next launch retries). The removed third-party
implementation attempted registration whenever its NFC toggle was on and showed
the server response plus the org/user flags it could read.

### Security notes

- The official app keeps the X25519 private key in `EncryptedSharedPreferences`
  with an Android Keystore master key. The removed third-party implementation
  used a private preference file and excluded it from cloud backup and device
  transfer; the current app's backup rules only cover the BLE key.
- The protocol has no phone-side nonce or replay counter; the HMAC covers the
  reader serial and the reader public key is static per tap. That is the
  official design — freshness is the reader's responsibility.
- No NFC telemetry is sent after a tap. The reader/cloud is the only party that
  learns about it (the official app only vibrates/notifies locally).

## Evaluation evidence (why NFC was dropped)

The NFC implementation was built, installed, and tested on a Pixel 9 Pro against
the org's DML readers (A/B doors). It was removed because the reader never
started an NFC exchange:

- `dumpsys nfc`: AID `A0000002471001` was registered with the HCE service as
  `*DEFAULT*`; while the app was foreground the preferred service was ours and
  `mIsObserveModeEnabled=false`.
- Tapping produced **zero** `HostEmulationManager` / APDU / polling events.
- Command API at test time: `mobile-nfc-enabled=false`,
  `ble-unlock-enabled=true`, `user-auto-ble-unlock-enabled=true`; the user's
  access profile: `MOBILE-NFC=false`, `BLUETOOTH=true`.
- The official Verkada Pass app's successful unlock at the same reader was
  Bluetooth: the logs showed an LE connection to reader `14:13:0B:C0:3F:50`, and
  with Bluetooth disabled the official app could not unlock.

That is why the reader/phone never exchanged NFC frames: Mobile NFC is disabled
for the org and user. Enabling Mobile NFC in Command (org, user, and door) would
be required before a live NFC tap could succeed. The app now implements the
working hands-free BLE path instead; see
[verkada-pass-handsfree-ble.md](verkada-pass-handsfree-ble.md).

### Pixel / Google Wallet Observe Mode (historical)

On Android 15/16 with Google Wallet as the payment app, the phone enters **NFC
Observe Mode** whenever no payment/NFC app is in front. In that state the reader
field is not routed to HCE at all, even when the AID is registered. The removed
implementation cleared it with `NfcAdapter.setObserveModeEnabled(false)` while
its activity was resumed; Wallet re-enabled it when the app backgrounded. This
is phone-side behavior, independent of Verkada.

### Diagnostic commands used

```powershell
# AID registration / routing / bound HCE services
adb shell dumpsys nfc | Select-String "AID cache|A0000002471001|Bound HCE|mIsSecureNfcEnabled|mIsObserveModeEnabled"

# Was the HCE service created?
adb logcat -s VerkadaNfc
```

`dumpsys nfc` showed `A0000002471001` under the AID cache with the HCE service as
default; no `HostEmulationManager` or APDU log followed a tap. The removed
service's code and resources (`data/NfcCrypto.kt`, `data/NfcKeyStore.kt`,
`data/NfcDiagnostics.kt`, `nfc/VerkadaNfcService.kt`, `res/xml/apdu_service.xml`,
manifest `NFC` permission/service) are no longer part of the app.

## HCE platform notes (historical)

These notes apply to the removed HCE implementation and to the official app's
NFC service, not to the current app.

- HCE works without a foreground activity; the service is started by the NFC
  stack when the reader selects the AID. The removed app's toggle had to enable
  its HCE component at least once after install.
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

The keypairs are separate in the official app: registering the BLE key does not
enable NFC, and vice versa. The current app has no NFC keypair.
