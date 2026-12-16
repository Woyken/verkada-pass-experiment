# BLE Capture Analysis Results

**Capture file:** `btsnooz_hci-20260521-131622.log`  
**Date:** 2025-05-21  
**Device:** Pixel 9 Pro (Android 16)  
**Location:** Near two Verkada door readers  

## Key Findings

### Verkada Readers Detected: 2

| Address | Major | Minor | Reader Serial | RSSI Range | Advert Count |
|---------|-------|-------|---------------|------------|--------------|
| `03:7D:F0:D2:DF:80` | 49886 | 41906 | `DMLX-PHHJ-EX9L` | -91 to -66 dBm | ~159 |
| `2F:7E:2E:B1:D8:BA` | 17620 | 26582 | `DMLD-HT99-NT7H` | -92 to -54 dBm | ~179 |

### iBeacon Parameters (both readers identical)

- **UUID:** `AC3EF23C-70D8-4773-97AD-B9A566A0FB40`
- **TX Power:** -75 dBm (calibrated reference at 1m)
- **Address Type:** Random (0x01)
- **Event Type:** 0x0010 (non-connectable, non-scannable directed)

### Serial-to-Beacon Mapping (confirmed)

```
SHA-256("DMLX-PHHJ-EX9L") → first 8 hex chars → C2DE A3B2 → major=49886, minor=41906 ✓
SHA-256("DMLD-HT99-NT7H") → first 8 hex chars → 44D4 67D6 → major=17620, minor=26582 ✓
```

### Phone BLE Activity (Peripheral Mode Active!)

The raw HCI dump reveals the phone was **actively advertising and scanning** during the capture:
- **42 `LE_SetExtAdv*` commands** — phone advertising its GATT services (FD3A/A4DD for Verkada peripheral mode)
- **`LE_SetExtScanEnable` / `LE_SetExtScanParams`** — phone scanning for FD3B readers (central mode)
- Watch traffic on handle 0x0040 (ATT WriteCmd to 0x001B, notifications from 0x0018)

### Reader GATT Connection (from bluetooth_manager dump)

Evidence from `bt_dump_temp.txt` shows a **reader DID connect** to the phone, but BEFORE the btsnoop started recording:

| Event | Local Time | UTC | Detail |
|-------|-----------|-----|--------|
| BT restart | 13:16:03 | 10:16:03 | Script disabled/enabled Bluetooth |
| Reader connects | 13:16:14 | 10:16:14 | `xx:xx:xx:xx:8a:73[random]` handle=0x0041 |
| Disconnect | 13:16:27 | 10:16:27 | `CONNECTION_TIMEOUT (0x08)` |
| btsnoop starts | 13:17:03 | 10:17:03 | **36 seconds AFTER disconnect!** |

**Critical fields from bluetooth_manager:**
```
is_locally_initiated: false  ← READER connected to PHONE (peripheral mode!)
address_type: RANDOM         ← Reader uses BLE random addresses
handle: 0x0041               ← Different from watch (0x0040)
disconnect_reason: 0x08      ← CONNECTION_TIMEOUT
```

### Why the Door Still Unlocked (inference, not trace)

The GATT connection **timed out** (0x08) yet the door **turned green**. The
capture itself contains no HTTP request/response, so the transport is inferred:

- The app may have detected the iBeacon and called HTTP `POST /unlock`
  (`unlockMethod: "nearby"`), or a user may have tapped a door button.
- The reader's GATT attempt did not complete in the captured window; that part
  is observed. The HTTP attribution is **not** present in btsnoop.

**This is consistent with `nearby` HTTP unlock independent of BLE GATT, but it
does not prove it.** The later hands-free GATT test (2026-12-14, reader
`14:13:0B:C0:3F:50`, commit `41bdf02`) is the live-confirmed GATT path.

### What Was NOT Observed in btsnoop

| Feature | Status | Reason |
|---------|--------|--------|
| FD3A service data (phone advertising) | ✅ HCI commands present | Phone WAS advertising, but btsnoop started after GATT exchange |
| FD3B service data (reader central trigger) | ❌ Not seen | No FD3B advertisers detected in scan results |
| GATT ATT operations on handle 0x0041 | ❌ Not captured | Connection happened 36s before btsnoop started |
| Unlock payloads (80-byte) | ❌ Not captured | Same timing issue |

### Other BLE Traffic

- **1 non-Verkada iBeacon:** `DA:BD:DC:FA:DF:73` (major=43690, minor=48059) — unrelated device
- **27 total unique advertising addresses** in capture
- **72 ATT WriteCmd** to handle 0x001B — Pixel Watch pre-existing BLE connection (handle 0x0040)
- **42 Extended Advertising HCI commands** from phone — advertising FD3A/A4DD services

## Technical Notes

### Extended Advertising Reports (Critical for Android 16)

The Pixel 9 Pro on Android 16 reports **ALL** BLE advertisements using Extended Advertising Reports (HCI LE Meta sub-event `0x0D`) instead of the legacy format (`0x02`). The analyzer has been updated to handle this.

**Per-entry format (24 bytes fixed + variable data):**
```
Offset  Size  Field
0       2     Event_Type (LE)
2       1     Address_Type
3       6     Address (little-endian)
9       1     Primary_PHY
10      1     Secondary_PHY
11      1     Advertising_SID
12      1     TX_Power (signed, 0x7F=unavailable)
13      1     RSSI (signed)
14      2     Periodic_Advertising_Interval
16      1     Direct_Address_Type
17      6     Direct_Address
23      1     Data_Length
24      N     AD structures
```

### AD Structure of Verkada iBeacon

```
02 01 04                          # Flags: BR/EDR Not Supported
1A FF 4C 00 02 15                 # Manufacturer Specific: Apple iBeacon
AC 3E F2 3C 70 D8 47 73          # UUID bytes 0-7
97 AD B9 A5 66 A0 FB 40          # UUID bytes 8-15
[MM MM] [mm mm]                   # Major (BE), Minor (BE)
B5                                # TX Power (-75 signed)
```

## Conclusions

### For the Widget App (Primary Goal)

The HTTP `nearby` path is **consistent with** the observed door open, but the
capture does not contain the HTTP request:

- The app may have used HTTP unlock triggered by beacon detection, or a manual
  button tap; the capture cannot distinguish them.
- No successful BLE GATT exchange is present in this capture either.
- The later hands-free GATT implementation is live-confirmed separately
  (`verkada-pass-handsfree-ble.md`).

### For BLE GATT Documentation (Academic)

To capture the actual GATT packet exchange for documentation:
1. **Do NOT restart Bluetooth** — use `capture-quick.ps1`
2. Ensure HCI snoop logging is enabled BEFORE approaching the door
3. Disconnect watch if possible (reduces noise)
4. After unlock, IMMEDIATELY pull bugreport
5. Look for ATT operations on handles OTHER than 0x0040 (watch)

### Remaining Open Questions

- Does the reader GATT exchange ever succeed in parallel with HTTP?
- What exact characteristics does the reader read from FD3A/A4DD services?
- Is the CONNECTION_TIMEOUT normal or caused by the BT restart?
