# Visteon Bluetooth Classic RFCOMM Protocol Specification (v1)

**Target Hardware:** Android Phone (RFCOMM Client) $\leftrightarrow$ Raspberry Pi 4 Model B / Raspberry Pi OS + BlueZ (RFCOMM Server)  
**Primary Transport:** Bluetooth Classic Secure RFCOMM  
**Alternative Transport:** BLE GATT (see [VISTEON_ESP32_BLE_PROTOCOL.md](./VISTEON_ESP32_BLE_PROTOCOL.md))  
**Protocol Version (`v`):** `1`  

---

## 1. Service & Connection Requirements

- **Android Role:** RFCOMM Client (`BluetoothDevice.createRfcommSocketToServiceRecord(RFCOMM_SERVICE_UUID)`).
- **Raspberry Pi Role:** RFCOMM SDP Server registered under BlueZ (`bluetoothd` / `sdptool` or BlueZ ProfileManager1 D-Bus API).
- **Custom Service UUID:** `7a541001-5649-5354-454f-4e5246430001` *(Note: dedicated UUID distinct from generic SPP `00001101-0000-1000-8000-00805f9b34fb`)*.
- **SDP Service Name:** `VisteonDashboardRFCOMM`
- **Security Requirement:** **Secure RFCOMM ONLY** (link-level Bluetooth pairing/bonding + encryption). Android strictly prohibits silent fallback to `createInsecureRfcommSocketToServiceRecord`.
- **Pre-Connect Sequence:**
  1. Cancel active Classic inquiry (`BluetoothAdapter.cancelDiscovery()`).
  2. Verify explicit user authorization (`AuthorizedDeviceStore`).
  3. Verify `device.bondState == BOND_BONDED`; if unbonded, initiate `createBond()` and wait for bonding completion.
  4. Connect secure RFCOMM socket off the main UI thread (`Dispatchers.IO`).

---

## 2. Byte-Level Framing Specification (RFCOMM Byte Stream)

Bluetooth Classic RFCOMM delivers an unframed byte stream (`InputStream` / `OutputStream`). Unlike BLE GATT, **NO MTU fragmentation** is applied. Every message is framed as:

```
+-----------------------------------+-----------------------------------+
|  4-byte uint32 Big-Endian Length  |      N bytes UTF-8 JSON Payload   |
|         (Network Byte Order)      |          (1 <= N <= 4096)         |
+-----------------------------------+-----------------------------------+
```

| Field | Offset | Size | Endianness / Encoding | Constraints |
|---|---|---|---|---|
| `payloadLength` | `0..3` | 4 bytes | Unsigned `uint32` Big-Endian | Must satisfy `1 <= payloadLength <= 4096` (`MAX_FRAME_PAYLOAD_BYTES`) |
| `jsonPayload` | `4..(4+N-1)` | `N` bytes | UTF-8 JSON (no null terminator) | Parsed via shared protocol codec (`BleProtocolCodec`) |

### Framing Rules
- **Partial Reads:** Receivers MUST buffer incoming bytes across `read()` calls until `4 + payloadLength` bytes are available.
- **Multi-Frame Reads:** Receivers MUST loop while `bufferedBytes >= 4 + nextPayloadLength` to extract multiple consecutive frames returned in a single socket `read()`.
- **Invalid Lengths:** Any frame declaring `payloadLength == 0` or `payloadLength > 4096` MUST be rejected immediately as a fatal framing error, closing/resetting the stream safely.
- **Incomplete Frames on Disconnect:** Buffered trailing bytes `< 4 + payloadLength` when EOF occurs are discarded safely without crashing or emitting partial JSON.
- **Serialized Atomic Writes:** All outbound frames pass through a bounded single-writer queue (`MAX_WRITE_QUEUE_SIZE = 32`). Once a frame write starts on `OutputStream`, the entire `[len][payload]` completes atomically—an in-flight frame is NEVER truncated or partially discarded when newer telemetry arrives.

---

## 3. Message Schemas & Examples

Every JSON frame shares the unified versioned envelope (`"v": 1`):

### 3.1 Outbound Navigation Telemetry (`"t": "nav_state"`)
Sent immediately on connection readiness (`READY`), upon navigation state transitions (`isNavigating`, `isRerouting`, `hasArrived`, `isVoiceMuted`), and coalesced at minimum `250 ms` intervals. Raw metric units (`meters`, `seconds`, `km/h`) and nullable fields (`null` when unavailable) are preserved.

```json
{
  "v": 1,
  "id": 14,
  "t": "nav_state",
  "p": {
    "act": true,
    "sim": true,
    "dst": "Phoenix Marketcity",
    "dlat": 12.9916,
    "dlon": 80.2165,
    "mt": "roundabout",
    "mm": "right",
    "rext": 2,
    "lanes": [
      { "ind": ["left"], "valid": false, "act": false, "v_ind": null },
      { "ind": ["straight", "right"], "valid": true, "act": true, "v_ind": "right" }
    ],
    "rd": "Anna Salai",
    "ins": "Velachery Main Rd",
    "rrt": false,
    "arr": false,
    "mute": false,
    "sdist_m": 184.5,
    "sdist_txt": "200 m",
    "rdist_m": 3420.0,
    "rdist_txt": "3.4 km",
    "rdur_s": 410.0,
    "rdur_txt": "7 min",
    "eta_ms": 1796105400000,
    "eta_txt": "3:10 pm",
    "lat": 13.0102,
    "lon": 80.2211,
    "brg": 175.0,
    "spd_kmh": 38.4,
    "ts_ms": 1796104990000
  }
}
```

#### New Navigation Readiness Keys (Backward Compatible)
| Key | Type | Meaning |
|---|---|---|
| `rext` | `int \| null` | Roundabout / rotary exit number (`StepManeuver.exit` or banner `exit-number`) |
| `lanes` | `array \| null` | Lane guidance items (`ind`: indications array, `valid`, `act`: preferred active lane, `v_ind`: valid indication) |
| `rrt` | `boolean` | `true` while automatic rerouting is in flight |
| `arr` | `boolean` | `true` once arrival milestone / callback fires |
| `mute` | `boolean \| null` | Actual voice guidance mute state (`null` when idle/unavailable) |

---

### 3.2 Inbound Commands (`"t": "cmd"`) & Acknowledgements (`"t": "cmd_res"`)

Command acknowledgements (`CONTROL` priority) jump ahead of unstarted queued `TELEMETRY` frames cleanly.

**Supported Commands:** `PING`, `GET_NAV`, `MUTE_NAV`, `UNMUTE_NAV`, `STOP_NAV`  
**Reserved Unimplemented Commands (`UNSUPPORTED_COMMAND`):** `MEDIA_PLAY`, `MEDIA_PAUSE`, `MEDIA_NEXT`, `MEDIA_PREV`, `CALL_ANSWER`, `CALL_DECLINE`, `CALL_END`

```json
{
  "v": 1,
  "id": 101,
  "t": "cmd",
  "p": { "cmd": "MUTE_NAV", "args": {} }
}
```
```json
{
  "v": 1,
  "id": 15,
  "t": "cmd_res",
  "p": {
    "req_id": 101,
    "cmd": "MUTE_NAV",
    "ok": true,
    "code": "OK",
    "msg": "Navigation voice muted (verified)",
    "nav": null,
    "data": {}
  }
}
```

Status codes: `OK`, `INVALID_STATE`, `UNSUPPORTED_COMMAND`, `UNKNOWN_COMMAND`, `DUPLICATE_COMMAND`, `UNAUTHORIZED`, `MALFORMED_REQUEST`.

---

## 4. Maneuver Type & Modifier Reference (for Raspberry Pi Cluster Icons)

All values come directly from `StepManeuver.Type` and `ManeuverModifier.Type`:

- **Maneuver Types (`mt`):**
  `turn`, `new name`, `depart`, `arrive`, `merge`, `on ramp`, `off ramp`, `fork`, `end of road`, `continue`, `roundabout`, `rotary`, `roundabout turn`, `notification`, `exit roundabout`, `exit rotary`, `use lane`.
- **Maneuver Modifiers (`mm`):**
  `uturn`, `sharp right`, `right`, `slight right`, `straight`, `slight left`, `left`, `sharp left`.
- **Lane Indications (`lanes[].ind`):**
  Direction tokens such as `left`, `slight left`, `sharp left`, `straight`, `slight right`, `right`, `sharp right`, `uturn`.

---

## 5. Security, Connection Lifecycle, & Raspberry Pi BlueZ Interoperability

1. **Authorization vs Authentication:**
   - Storing a peer Bluetooth MAC address in `AuthorizedDeviceStore` represents **explicit user authorization/consent only** — it is **NOT cryptographic authentication** (Bluetooth addresses can be spoofed in hardware).
   - Cryptographic link security relies on **Bluetooth Classic Pairing/Bonding + Link Encryption** enforced by `createRfcommSocketToServiceRecord`, paired with active peer address verification on inbound commands and bounded `64`-ID replay/duplicate rejection.
2. **Connection & Reconnection Behaviour:**
   - Unexpected socket closure triggers up to `3` bounded reconnect attempts (`2 s`, `4 s`, `8 s`) **only** when Bluetooth is enabled, not manually disconnected, and the peer remains bonded (`BOND_BONDED`).
   - Manual disconnect or turning Bluetooth OFF stops discovery, drains/clears queues, closes `InputStream`/`OutputStream`/`BluetoothSocket`, and stops the foreground service (`VisteonBleService`).
3. **Raspberry Pi 4 / BlueZ Server Requirements:**
   - Advertise RFCOMM channel via SDP / D-Bus `org.bluez.Profile1` with UUID `7a541001-5649-5354-454f-4e5246430001`.
   - Ensure adapter is pairable/discoverable during initial setup (`bluetoothctl pairable on`, SSP Just Works or Numeric Comparison).
   - Read 4-byte uint32 BE length prefix before reading `N` UTF-8 bytes; write exact 4-byte uint32 BE length prefix before writing JSON `cmd` responses.
   - Maintain single active physical transport on Android (`Bluetooth Classic` OR `BLE`, never both simultaneously).
