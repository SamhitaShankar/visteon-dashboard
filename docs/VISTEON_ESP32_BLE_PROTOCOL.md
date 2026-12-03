# Visteon ESP32 BLE GATT Protocol Specification (v1)

**Architecture:** Android Phone = BLE Central / GATT Client | ESP32 DevKit (3.5" SPI TFT) = BLE Peripheral / GATT Server  
**Protocol Version (`v`):** `1`  
**Character Encoding:** UTF-8 JSON payloads inside binary-framed BLE GATT packets  

---

## 1. GATT Service & Characteristics

| Entity | UUID | Role / Direction | Properties | Notes |
|---|---|---|---|---|
| **Visteon Cluster Service** | `7a540001-5649-5354-454f-4e424c450001` | Primary Service | — | Advertised/discovered custom 128-bit UUID |
| **Telemetry Write** | `7a540002-5649-5354-454f-4e424c450001` | Phone → ESP32 | `WRITE` (preferred) / `WRITE_NO_RESPONSE` fallback | Framed `nav_state` (and future `media_state` / `call_state`) writes |
| **Command Notify** | `7a540003-5649-5354-454f-4e424c450001` | ESP32 → Phone | `NOTIFY` + CCCD (`00002902-0000-1000-8000-00805f9b34fb`) | Framed `cmd` notifications from ESP32 UI controls |
| **Command Result Write** | `7a540004-5649-5354-454f-4e424c450001` | Phone → ESP32 | `WRITE` | Framed `cmd_res` acknowledgements & errors |
| **Device Info & Capabilities** | `7a540005-5649-5354-454f-4e424c450001` | ESP32 → Phone | `READ` | Static/cached UTF-8 `dev_info` JSON (raw or framed) |

---

## 2. MTU, Packet Framing, & Byte Ordering

- **Default BLE MTU:** `23` bytes (`ATT_PAYLOAD_SIZE = 20` bytes after 3-byte ATT header).
- **Target Requested MTU:** `247` bytes (`ATT_PAYLOAD_SIZE = 244` bytes). Both sides MUST operate correctly at `ATT_PAYLOAD_SIZE = 20` if MTU negotiation fails or is capped by hardware.
- **Max Logical Message Size:** `1024` UTF-8 bytes (`MAX_MESSAGE_BYTES = 1024`).
- **Max Chunks Per Message:** `128` (`MAX_CHUNKS = 128`). At default `MTU = 23`, each packet carries `20 - 6 = 14` payload bytes (`ceil(1024 / 14) = 74 <= 128`).
- **Reassembly Limits:** Max `4` concurrent incomplete assemblies; assembly timeout = `5000 ms`; duplicate cache window = `64` message IDs.

### Binary Frame Header (6 bytes, Network / Big-Endian Byte Order)

| Offset | Size | Type | Field | Constraints |
|---|---|---|---|---|
| `0` | 1 | `uint8` | `protoVersion` | Must equal `1` |
| `1..2` | 2 | `uint16` BE | `messageId` | Big-Endian `(hi << 8) \| lo`, range `1..65535` |
| `3` | 1 | `uint8` | `chunkIndex` | `0 .. (chunkCount - 1)` |
| `4` | 1 | `uint8` | `chunkCount` | `1 .. 128` |
| `5` | 1 | `uint8` | `flags` | Bit `0` (`0x01`) = `START` (`chunkIndex == 0`), Bit `1` (`0x02`) = `END` (`chunkIndex == chunkCount - 1`) |
| `6..N` | `1..attPayload-6` | bytes | `fragment` | Slice of UTF-8 JSON payload |

---

## 3. UTF-8 JSON Message Envelope

Every complete reassembled message is a JSON object:

```json
{
  "v": 1,
  "id": 42,
  "t": "nav_state",
  "p": { ... }
}
```

### Message Types (`"t"`)

- `"nav_state"` — Active/idle turn-by-turn telemetry snapshot (Phone → ESP32).
- `"cmd"` — Request from ESP32 to Phone (ESP32 → Phone).
- `"cmd_res"` — Response to `"cmd"` (Phone → ESP32).
- `"dev_info"` — ESP32 device capabilities (ESP32 → Phone).
- Reserved for future phases (schema reserved, ignored/unsupported in Day 3): `"media_state"`, `"call_state"`, `"media_cmd"`, `"call_cmd"`.

---

## 4. Payload Schemas & Units

### 4.1 `"nav_state"` Payload (`p`)

Raw metric units are preserved (`null` when unavailable; never fabricated).

| Key | JSON Type | Unit / Value | Notes |
|---|---|---|---|
| `act` | `boolean` | flag | `true` during active navigation, `false` when idle/ended |
| `sim` | `boolean` | flag | `true` for simulated route, `false` for live GPS |
| `dst` | `string \| null` | text | Selected destination label |
| `dlat` | `number \| null` | degrees | Destination WGS84 latitude |
| `dlon` | `number \| null` | degrees | Destination WGS84 longitude |
| `mt` | `string \| null` | string | Maneuver type (e.g., `"turn"`, `"roundabout"`, `"arrive"`) |
| `mm` | `string \| null` | string | Maneuver modifier (e.g., `"left"`, `"slight right"`) |
| `rd` | `string \| null` | text | Current / upcoming street name |
| `ins` | `string \| null` | text | Upcoming instruction text |
| `sdist_m` | `number \| null` | **meters** | Raw remaining distance to next maneuver |
| `sdist_txt` | `string \| null` | text | Pre-formatted maneuver distance |
| `rdist_m` | `number \| null` | **meters** | Raw remaining route distance |
| `rdist_txt` | `string \| null` | text | Pre-formatted remaining route distance |
| `rdur_s` | `number \| null` | **seconds** | Raw remaining duration |
| `rdur_txt` | `string \| null` | text | Pre-formatted remaining duration |
| `eta_ms` | `number \| null` | epoch ms | Estimated arrival Unix timestamp (UTC ms) |
| `eta_txt` | `string \| null` | text | Pre-formatted local ETA string |
| `lat` | `number \| null` | degrees | Vehicle latitude |
| `lon` | `number \| null` | degrees | Vehicle longitude |
| `brg` | `number \| null` | degrees | Vehicle bearing (`0..360`) |
| `spd_kmh` | `number \| null` | **km/h** | Vehicle speed |
| `ts_ms` | `number` | epoch ms | Snapshot generation timestamp |

### 4.2 `"cmd"` Payload (`p`) & `"cmd_res"` Acknowledgement

**Request (`"t": "cmd"`):**
```json
{
  "v": 1,
  "id": 1001,
  "t": "cmd",
  "p": {
    "cmd": "PING",
    "args": {}
  }
}
```

**Supported Commands:**
- `PING` → Returns `ok: true, code: "OK", msg: "pong"`, `data: {"proto_v": "1", "nav_active": "true|false"}`.
- `GET_NAV` → Returns `ok: true, code: "OK"`, plus serialized `"nav"` payload and triggers immediate telemetry refresh when connected.
- `MUTE_NAV` → Mutes active navigation voice guidance. Returns `OK` only if actually executed; `INVALID_STATE` if not navigating.
- `UNMUTE_NAV` → Unmutes active navigation voice guidance. Returns `OK` only if executed; `INVALID_STATE` if not navigating.
- `STOP_NAV` → Cancels active turn-by-turn navigation. Returns `OK` only if executed; `INVALID_STATE` if not navigating.

**Reserved Future Commands (return `ok: false, code: "UNSUPPORTED_COMMAND"`):**
`MEDIA_PLAY`, `MEDIA_PAUSE`, `MEDIA_NEXT`, `MEDIA_PREV`, `CALL_ANSWER`, `CALL_DECLINE`, `CALL_END`.

**Response (`"t": "cmd_res"`):**
```json
{
  "v": 1,
  "id": 7,
  "t": "cmd_res",
  "p": {
    "req_id": 1001,
    "cmd": "PING",
    "ok": true,
    "code": "OK",
    "msg": "pong",
    "nav": null,
    "data": { "proto_v": "1", "nav_active": "false" }
  }
}
```

Status codes: `"OK"`, `"INVALID_STATE"`, `"UNSUPPORTED_COMMAND"`, `"UNKNOWN_COMMAND"`, `"DUPLICATE_COMMAND"`, `"UNAUTHORIZED"`, `"MALFORMED_REQUEST"`.

---

## 5. Security & Reliability Requirements

1. **User-Authorized Pairing/Association:** Android rejects incoming commands (`UNAUTHORIZED`) unless received from an active user-authorized peripheral address stored in `AuthorizedDeviceStore` (or explicit local debug loopback test runner). No MAC addresses are hardcoded.
2. **Duplicate & Stale Protection:**
   - Binary frame IDs already completed in the recent `64`-ID window are dropped cleanly.
   - Command request IDs (`id`) already processed in the active session return `DUPLICATE_COMMAND` without re-executing side effects.
3. **Bounded Buffers & Throttling:**
   - Outgoing telemetry writes coalesce latest `VisteonNavigationState` and enforce `250 ms` minimum send interval + content change detection.
   - Initial snapshot sent immediately upon connection readiness; inactive snapshot sent when navigation ends.
   - Serialized GATT operation queue capped at `32` operations; stale queued telemetry writes are dropped if congested.

---

## 7. Day 4 Media Telemetry, Commands & Bounded Artwork Transfer

The Day 4 media protocol reuses the exact same versioned JSON message schema (`media_state`, `artwork_meta`, `artwork_chunk`, `artwork_end`, and `MEDIA_*` commands over `RX Control` / `TX Telemetry`), framed identically over BLE packet headers (`4`-byte ATT framing).

- **BLE Queue Priority:** `CONTROL > TELEMETRY > ARTWORK` inside `BleGattOperationQueue`.
- **BLE Artwork Chunk Cap:** `450 B` raw JPEG bytes per `artwork_chunk` payload (`<= 24 KB` total compressed JPEG, max `256x256` px, SHA-256 verified), paced 1 chunk at a time at lowest `ARTWORK` priority so BLE notifications for navigation maneuvers and command ACKs are never starved.
- **Media Commands:** `MEDIA_PLAY`, `MEDIA_PAUSE`, `MEDIA_NEXT`, `MEDIA_PREV`, `MEDIA_SEEK` (`pos_ms`), `MEDIA_GET_STATE`, `MEDIA_VOLUME_UP`, `MEDIA_VOLUME_DOWN`, `MEDIA_SET_VOLUME` (`vol`). Call commands (`CALL_ANSWER`, `CALL_DECLINE`, `CALL_END`) remain reserved (`UNSUPPORTED_COMMAND`).
- **Progress Extrapolation:** `media_state` is coalesced (not sent every second); `pos_ts` uses Android `SystemClock.elapsedRealtime()` monotonic ms. Receivers extrapolate playing progress independently using their own local monotonic clock from packet receipt time rather than assuming synchronized clocks.
- See [VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md](VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md) Section 6 for complete JSON field definitions.

---

## 8. Day 5A Notification & Incoming Call Alerts

- **Message Types:** `"notif_event"` (`BleNotificationEventEnvelope`) and `"notif_state"` (`BleNotificationStateEnvelope`) reuse the same `4`-byte ATT packet framing (`MAX_MESSAGE_BYTES = 1024 B`; long message previews are automatically truncated before encoding to fit within BLE bounds).
- **Queue Priority:** `CONTROL > TELEMETRY > NOTIFICATION > ARTWORK` inside `BleGattOperationQueue`. Call alerts and message notifications preempt bulk artwork chunks without starving command ACKs or navigation telemetry.
- **Privacy & Lifecycle:** `SENDER_AND_PREVIEW`, `SENDER_ONLY`, or `APP_ONLY` privacy filtering runs **before** serialization. Expired/dismissed notifications are never pushed on reconnect (`notif_state` synchronizes only non-expired alerts), and `CALL_ANSWER`, `CALL_DECLINE`, `CALL_END` remain reserved (`UNSUPPORTED_COMMAND`).
- See [VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md](VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md) Section 7 for full schemas and examples.

---

## 9. Day 6C.1 Complete Route Geometry & Lifecycle Synchronization

- **Message Types:** `"route_meta"`, `"route_chunk"`, `"route_end"`, `"route_clear"`, plus additive `sid`, `rid`, `rev`, `rtot_m`, `rtrav_m`, `rprog` fields on `"nav_state"`, and command `"GET_ROUTE"`.
- **Fragmentation & MTU:** Every message uses the same `6`-byte BLE binary header (`MAX_MESSAGE_BYTES = 1024 B`, `ATT_PAYLOAD_SIZE = 20 B` at MTU 23, `244 B` at MTU 247). Each `route_chunk` carries up to **`450 B`** raw UTF-8 `polyline6` slice Base64-encoded inside `p.d` (`<= 750 B` JSON envelope, safely under `1024 B` even on MTU 23).
- **Queue Priority:** `CONTROL > TELEMETRY > NOTIFICATION > ROUTE > ARTWORK` inside `BleGattOperationQueue`. Urgent commands, live telemetry, and incoming calls preempt `ROUTE` packets, and `ARTWORK` is shed ahead of `ROUTE` under queue pressure.
- **Integrity & Lifecycle:** Uses SHA-256 + byte-length validation, `polyline6` (`prec = 6`), session/revision tracking (`rev` increments on reroute, unchanged on Home resume), explicit `route_clear` on completion/cancellation, and automatic sync on connect/reconnect (`onTransportReady`).
- See [VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md](VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md) Section 8 for full JSON schemas, receiver requirements, and representative fixtures.

---

## 10. Day 6C.2 & 6C.3 Vehicle Telemetry & Variable-Speed Simulation Extension

- **Message Type & Additive Nav Fields:** Adds `"veh_state"` (`BleVehicleTelemetryEnvelope`), additive `spd_mps`, `acc_mps2`, `hacc_m`, `src`, `mov`, `loc_stat`, `fix_ms` on `"nav_state"`, and command `"GET_VEHICLE"` over the exact same `6`-byte BLE binary packet header (`MAX_MESSAGE_BYTES = 1024 B`; both MTU `23` and MTU `247` supported).
- **Queue Priority & Coalescing:** Runs at `Priority.TELEMETRY` (`CONTROL > TELEMETRY > NOTIFICATION > ROUTE > ARTWORK`) coalesced at ~`250 ms` (~4 Hz). During active navigation with a valid/fresh fix, `nav_state` carries fused vehicle speed/acceleration; outside navigation or on `UNAVAILABLE`/`STALE`/`NO_PERMISSION`, `veh_state` transmits independently.
- **Background & Foreground Service Compliance:** `VisteonBleService` declares `foregroundServiceType="connectedDevice|location"` (activating location FGS on Android 14+ only when runtime location permission is granted, with zero `ACCESS_BACKGROUND_LOCATION`), keeping real GPS dashboard tracking running across screen switches and screen lock while an authorized session is active.
- **Acceleration Semantics:** `acc_mps2` is derived strictly from smoothed GPS horizontal speed deltas (with conservative Haversine distance fallback) rather than raw phone accelerometer axes, and `VariableSpeedRouteSimulator` feeds synchronized variable-speed acceleration, braking, cruise, temporary stops, reroutes, and arrival directly into MapLibre's `LocationEngine`.
- See [VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md](VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md) Section 9 for complete schema tables and all 8 JSON fixtures (real tracking without nav, active nav, simulated acceleration, simulated braking, stationary, GPS unavailable, stale location, and navigation cancelled with active dashboard tracking).

---

## 11. Day 6C.4 Unified Integration Contract & Atomic Queue Hardening

- **Unified Reference & Fixtures:** All message types, additive fields (`dev_info` capability/availability payload, `man_id` stable maneuver identity on `nav_state`), commands (`GET_CAPABILITIES`, `GET_SYNC`, `PING` RTT echo), queue rules, and receiver requirements are consolidated in **[VISTEON_DASHBOARD_INTEGRATION.md](VISTEON_DASHBOARD_INTEGRATION.md)** with machine-readable fixtures in **[protocol-fixtures/](protocol-fixtures/)**.
- **Atomic BLE Group Protection:** `BleGattOperationQueue` protects any started multi-fragment group (`CONTROL`, `TELEMETRY`, `NOTIFICATION`, `ROUTE`, `ARTWORK`) from mid-message interleaving or partial fragment shedding even under combined route + artwork congestion at MTU `23`.
