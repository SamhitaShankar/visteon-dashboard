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

---

## 6. Day 4 Media Telemetry, Commands & Bounded Artwork Transfer

### 6.1 Outgoing `media_state` (`"t": "media_state"`)
Sent upon connection readiness and whenever active media metadata, playback state, supported actions, stream volume, artwork availability, or playback anchor shifts cleanly (position ticks during steady playback are NOT spammed — clients extrapolate smoothly from the latest position anchor).

- **Playback Progress Extrapolation on Raspberry Pi (No Clock Sync Assumed):**
  - `pos_ts` is populated from Android's monotonic `SystemClock.elapsedRealtime()` domain (`PlaybackState.getLastPositionUpdateTime()`), **not** Unix wall time, and should be treated as a phone-side monotonic anchor identifier rather than compared directly against the Pi's clock.
  - When the Raspberry Pi receives a `media_state` message, record the Pi's own local monotonic clock at receipt (`pi_rx_monotonic_ms`, e.g., `time.monotonic() * 1000`).
  - While `state == "PLAYING"`, compute the displayed playback position independently on the Pi as:
    `pos = clamp(pos_ms + (pi_now_monotonic_ms - pi_rx_monotonic_ms) * (spd ?: 1.0), 0, dur_ms)` (when `dur_ms > 0`).
  - When `state` is `PAUSED`, `BUFFERING`, `STOPPED`, `ERROR`, or `UNAVAILABLE`, freeze displayed progress at `pos_ms` (or `0` when `act == false` / `pos_ms == null`).
  - Each newly arrived `media_state` packet replaces the Pi's `(pos_ms, spd, pi_rx_monotonic_ms)` anchor immediately (handling seeks, pause/resume transitions, track changes, and speed updates).

```json
{
  "v": 1,
  "id": 12,
  "t": "media_state",
  "p": {
    "perm": true,
    "act": true,
    "pkg": "com.spotify.music",
    "app": "Spotify",
    "title": "Midnight City",
    "artist": "M83",
    "album": "Hurry Up, We're Dreaming",
    "state": "PLAYING",
    "pos_ms": 42500,
    "dur_ms": 243000,
    "spd": 1.0,
    "pos_ts": 8412500,
    "acts": { "play": false, "pause": true, "next": true, "prev": true, "seek": true },
    "vol": 9,
    "max_vol": 15,
    "art": true,
    "art_id": "a1b2c3d4e5f60718",
    "ts_ms": 1733059200100
  }
}
```

### 6.2 Media Control Commands (`"t": "cmd"`)
All commands return `"t": "cmd_res"` with `"data": { "dispatched": "true|false", "confirmed_state_changed": "true|false" }` so transport dispatch is distinguished cleanly from confirmed MediaController playback state or volume updates:

| Command | Args | Preconditions / Behaviour |
|---|---|---|
| `MEDIA_PLAY` | none | Dispatches `TransportControls.play()` when session active and `canPlay`. |
| `MEDIA_PAUSE` | none | Dispatches `TransportControls.pause()` when session active and `canPause`. |
| `MEDIA_NEXT` | none | Dispatches `TransportControls.skipToNext()` when session active and `canNext`. |
| `MEDIA_PREV` | none | Dispatches `TransportControls.skipToPrevious()` when session active and `canPrevious`. |
| `MEDIA_SEEK` | `pos_ms` | Integer `>= 0` (also accepts `position_ms` or `ms`). Clamped if duration known; `MALFORMED_REQUEST` if missing/negative. |
| `MEDIA_GET_STATE` | none | Refreshes active sessions and embeds current `media` snapshot inside `cmd_res.p.media`. |
| `MEDIA_VOLUME_UP` | none | Adjusts `STREAM_MUSIC` +1 step; returns `confirmed_state_changed: "true"` if volume changed. |
| `MEDIA_VOLUME_DOWN` | none | Adjusts `STREAM_MUSIC` -1 step. |
| `MEDIA_SET_VOLUME` | `vol` | Integer in `0..max_vol` (also accepts `volume` or `level`); `MALFORMED_REQUEST` outside range. |

Call commands (`CALL_ANSWER`, `CALL_DECLINE`, `CALL_END`) remain reserved and return `UNSUPPORTED_COMMAND`.

### 6.3 Paced Chunked Album Artwork (`artwork_meta`, `artwork_chunk`, `artwork_end`)
- Android extracts `METADATA_KEY_ALBUM_ART` / `DISPLAY_ICON` / URI bitmaps off the main thread, scales down to at most `256x256` (`160x160` fallback), encodes JPEG <= `24 KB`, and keys transfers by `art_id` (16-hex-char SHA-256 prefix).
- **Queue Priority:** `CONTROL > TELEMETRY > MEDIA > ARTWORK`. Artwork sends 1 chunk at a time (`ARTWORK` lowest priority) so navigation telemetry and ACKs are never starved.
- **Chunk Payload Cap:** `2048 B` raw binary per chunk over RFCOMM (`450 B` raw binary over BLE GATT), Base64-encoded in `"d"`.
- **Sequence:**
  1. `artwork_meta`: `{ "art_id", "mime": "image/jpeg", "bytes", "w", "h", "chunks", "chunk_bytes", "sha256" }`
  2. `artwork_chunk`: `{ "art_id", "seq": 0..N-1, "tot": N, "d": "<base64>" }`
  3. `artwork_end`: `{ "art_id", "status": "COMPLETE" | "CANCELED" | "ERROR", "chunks_sent" }`
- Skip or track change cancels any active artwork transfer immediately (`artwork_end` with `status: "CANCELED"`). Receiver must verify full SHA-256 hash before displaying.

### 6.4 Navigation Voice & Music Coexistence Note
MapLibre navigation TTS (`SpeechPlayerProvider` / `AndroidSpeechPlayer` / `Api26AudioFocusDelegate`) uses `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` + `CONTENT_TYPE_SPEECH` with `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`, releasing focus immediately on utterance completion, `onStop`, `onError`, `setMuted(true)`, `onOffRoute`, and `onDestroy`. Android OS / `AudioFlinger` determines exact duck attenuation without a public third-party API to override duck percentage safely.

---

## 7. Day 5A Notification & Incoming Call Alerts

### 7.1 Outgoing `notif_event` (`"t": "notif_event"`)
Emitted for supported notifications (Default SMS app, WhatsApp, Instagram DMs) and structured incoming/active call alerts (Cellular Dialer, WhatsApp Calls, Instagram Calls), plus lifecycle operations (`"POST"`, `"UPDATE"`, `"REMOVE"`, `"EXPIRE"`).

```json
{
  "v": 1,
  "id": 24,
  "t": "notif_event",
  "p": {
    "eid": "3f9a1c2e4b8d102a-2",
    "op": "POST",
    "type": "MESSAGE",
    "prio": "NORMAL_MESSAGE",
    "cat": "WHATSAPP",
    "pkg": "com.whatsapp",
    "app": "WhatsApp",
    "sender": "Asha",
    "preview": "Meet at Starbucks exit in 10m",
    "grp": "Weekend Drive",
    "call_state": null,
    "snd": "ORIGINAL_APP_SOUND",
    "priv": "SENDER_AND_PREVIEW",
    "sim": false,
    "ts_ms": 1733068000000,
    "exp_ms": 1733068005000,
    "ttl_ms": 5000
  }
}
```

### 7.2 Outgoing `notif_state` (`"t": "notif_state"`)
Synchronizes active non-expired notification/call state immediately upon RFCOMM/BLE connection readiness (`onTransportReady`) and whenever active state or privacy/sound preferences change.

```json
{
  "v": 1,
  "id": 25,
  "t": "notif_state",
  "p": {
    "perm": true,
    "dnd": false,
    "snd": "ORIGINAL_APP_SOUND",
    "priv": "SENDER_AND_PREVIEW",
    "call": {
      "eid": "7a11c02b99e40012-3",
      "op": "SYNC",
      "type": "CALL_ALERT",
      "prio": "HIGH_CALL",
      "cat": "PHONE_CALL",
      "pkg": "com.google.android.dialer",
      "app": "Phone",
      "sender": "Dad",
      "preview": "Incoming mobile call",
      "grp": null,
      "call_state": "RINGING",
      "snd": "ORIGINAL_APP_SOUND",
      "priv": "SENDER_AND_PREVIEW",
      "sim": false,
      "ts_ms": 1733068010000,
      "exp_ms": 1733068070000,
      "ttl_ms": 58200
    },
    "msg": null,
    "ts_ms": 1733068011800
  }
}
```

### 7.3 Priority, Privacy, Lifecycle & Sound Rules
- **RFCOMM Queue Priority:** `CONTROL > TELEMETRY > NOTIFICATION > MEDIA > ARTWORK`. Incoming calls and notifications preempt bulk artwork transfers and queued media state without starving command ACKs or navigation telemetry.
- **Privacy Enforcement (`priv`):** Applied **before** Bluetooth serialization:
  - `SENDER_AND_PREVIEW`: Sends `app`, `sender`, `grp`, and `preview` (truncated).
  - `SENDER_ONLY`: Sets `preview = null`.
  - `APP_ONLY`: Sets `sender = null`, `grp = null`, `preview = null`.
- **Lifecycle & Reconnection:**
  - `CALL_ALERT` (`HIGH_CALL`) takes precedence over `MESSAGE` (`NORMAL_MESSAGE`).
  - Messages automatically expire after configured duration (`3s`, `5s` default, or `10s`), emitting `op: "EXPIRE"`.
  - Pre-existing notifications are **not** replayed when `NotificationListenerService` connects; expired or locally dismissed items are **not** re-sent after Bluetooth reconnection.
  - Dashboard dismissal removes only Visteon/Bluetooth state and never cancels the original Android notification.
- **Sound & Call Controls:** Phone notification sounds are preserved natively (`ORIGINAL_APP_SOUND` default; `SILENT_DASHBOARD` disables any Visteon sound without changing Android DND/channels/global volume). Call control commands (`CALL_ANSWER`, `CALL_DECLINE`, `CALL_END`) remain reserved for Day 5B (`UNSUPPORTED_COMMAND`).

---

## 8. Day 6C.1 Complete Route Geometry & Lifecycle Synchronization

### 8.1 Additive `nav_state` Identity & Route Progress Fields

`nav_state` preserves all existing fields and adds optional identity/progress fields for completed vs. remaining route rendering on the Raspberry Pi MapLibre map:

| Key | JSON Type | Unit / Value | Notes |
|---|---|---|---|
| `sid` | `string \| null` | session ID | Unique navigation session identifier |
| `rid` | `string \| null` | route ID | 16-char SHA-256 prefix of authoritative UTF-8 `polyline6` geometry |
| `rev` | `integer \| null` | counter `>= 1` | Increments on every reroute geometry change |
| `rtot_m` | `number \| null` | **meters** | Total route distance from authoritative `DirectionsRoute.distance` |
| `rtrav_m` | `number \| null` | **meters** | Distance traveled along current route (`RouteProgress.distanceTraveled`) |
| `rprog` | `number \| null` | fraction `0.0..1.0` | Clamped traveled fraction (`RouteProgress.fractionTraveled`) |

### 8.2 Route Geometry Transfer Sequence (`route_meta`, `route_chunk`, `route_end`, `route_clear`)

- **Source & Encoding:** Extracted directly from MapLibre/Valhalla `DirectionsRoute.geometry` using Google Encoded Polyline Algorithm at **precision 6 (`enc: "polyline6"`, `prec: 6`)** (no synthetic routes or re-calculation on Phone or RPi).
- **Queue Priority:** `CONTROL > TELEMETRY > NOTIFICATION > MEDIA > ROUTE > ARTWORK` inside `RfcommWriteQueue` (and `CONTROL > TELEMETRY > NOTIFICATION > ROUTE > ARTWORK` inside `BleGattOperationQueue`). Paced 1 chunk at a time so urgent commands, turn telemetry, and call alerts are never blocked.
- **Bounds:** `MAX_ROUTE_GEOMETRY_BYTES = 524,288 B` (`512 KB`); raw UTF-8 slice per chunk is **`2048 B`** over Classic RFCOMM (`<= 4096 B` frame limit) and **`450 B`** over BLE GATT (`<= 1024 B` message limit, MTU 23/247 safe), Base64-encoded in `route_chunk.p.d`.

#### Outgoing `route_meta` Fixture (`"t": "route_meta"`)
```json
{
  "v": 1,
  "id": 101,
  "t": "route_meta",
  "p": {
    "sid": "nav-1733160000000-1",
    "rid": "9c4e1a2b7f0d8831",
    "rev": 1,
    "enc": "polyline6",
    "prec": 6,
    "bytes": 6240,
    "chunks": 4,
    "chunk_bytes": 2048,
    "sha256": "9c4e1a2b7f0d88315544aabbccddeeff00112233445566778899aabbccddeeff",
    "dist_m": 12450.0,
    "dur_s": 960.0,
    "olat": 12.971600,
    "olon": 77.594563,
    "dlat": 13.082680,
    "dlon": 80.270718,
    "dst": "Chennai Central",
    "sim": true,
    "ts_ms": 1733160000000
  }
}
```

#### Outgoing `route_chunk` Fixture (`"t": "route_chunk"`)
```json
{
  "v": 1,
  "id": 102,
  "t": "route_chunk",
  "p": {
    "sid": "nav-1733160000000-1",
    "rid": "9c4e1a2b7f0d8831",
    "rev": 1,
    "seq": 0,
    "tot": 4,
    "d": "cWV7ZWlBfmN8fHFD"
  }
}
```

#### Outgoing `route_end` Fixture (`"t": "route_end"`)
```json
{
  "v": 1,
  "id": 106,
  "t": "route_end",
  "p": {
    "sid": "nav-1733160000000-1",
    "rid": "9c4e1a2b7f0d8831",
    "rev": 1,
    "status": "COMPLETE",
    "chunks_sent": 4,
    "ts_ms": 1733160001250
  }
}
```
Terminal `status` values: `"COMPLETE"`, `"CANCELED"`, `"SUPERSEDED"`, `"CLEARED"`, `"ERROR"`.

#### Outgoing `route_clear` Fixture (`"t": "route_clear"`)
```json
{
  "v": 1,
  "id": 107,
  "t": "route_clear",
  "p": {
    "sid": "nav-1733160000000-1",
    "reason": "NAV_ENDED_OR_CANCELED",
    "ts_ms": 1733160500000
  }
}
```

#### On-Demand `GET_ROUTE` Command (`"t": "cmd"`)
RPi can request re-synchronization at any time with `{"cmd": "GET_ROUTE", "args": {}}`. Android returns `cmd_res` (`data` with `sid`, `rid`, `rev`) and restarts route geometry transfer if navigating.

### 8.3 Receiver (Raspberry Pi Dashboard) Requirements

1. **Assemble & Verify Integrity:** Buffer `route_chunk` slices matching the active `(sid, rid, rev)`. Base64-decode in `seq` order, verify total byte length equals `bytes` and SHA-256 equals `sha256`, then decode `polyline6` (`1e-6` degrees) only when `route_end.status == "COMPLETE"`.
2. **Stale / Duplicate / Superseded Rejection:** Discard any `route_meta` with `rev` lower than the latest committed revision for `sid`, any chunks whose `(sid, rid, rev)` does not match the active assembly, and any incomplete assembly superseded by a newer `route_meta` or `route_end` (`"CANCELED"` / `"SUPERSEDED"`).
3. **Resumption & Clearing:** Resuming navigation on Android from Home keeps `(sid, rid, rev)` unchanged without regenerating or retransmitting the route. When `route_clear` arrives or `nav_state.act == false`, clear the rendered route immediately so obsolete routes cannot persist or be restored by delayed frames.
4. **Completed vs. Remaining Visualization:** Split the decoded polyline at the nearest point to live `(lat, lon)` using `(rtrav_m, rdist_m, rprog)` from `nav_state` whenever `nav_state.sid/rid/rev` match the committed route.

---

## 9. Day 6C.2 & 6C.3 Vehicle Telemetry & Variable-Speed Simulation Extension (Additive `v: 1`)

All Classic RFCOMM and BLE GATT transports now stream continuous, synchronized vehicle location, speed, and longitudinal acceleration telemetry alongside navigation and simulation.

### 9.1 Telemetry Architecture, Sampling & Queue Behavior

- **Unified Authoritative State (`VehicleTelemetryState`):** Single processor (`VehicleDynamicsProcessor`) fuses real GPS fixes during navigation (via MapLibre `RouteProgress`), real GPS fixes outside navigation during an authorized dashboard session (`VisteonLocationTracker`), and time-integrated `VariableSpeedRouteSimulator` fixes during simulated guidance.
- **Foreground Compliance:** `VisteonBleService` declares `foregroundServiceType="connectedDevice|location"` (activating the `location` foreground service capability on Android 14+ only when `ACCESS_FINE_LOCATION` or `ACCESS_COARSE_LOCATION` is granted; no `ACCESS_BACKGROUND_LOCATION` requested).
- **Dashboard Tracking Outside Navigation:** Continues updating `veh_state` while switching Android screens, minimizing the app, or locking the phone as long as the foreground service is active, dashboard tracking is enabled, permission is granted, and GPS is available.
- **4 Hz Coalesced Streaming & Queue Priority:** Telemetry transmits at ~`250 ms` (~4 Hz) using `Priority.TELEMETRY` (`CONTROL > TELEMETRY > NOTIFICATION > ROUTE > ARTWORK`), coalescing queued telemetry frames so stale samples never accumulate. During active navigation with a valid/fresh fix, `nav_state` carries the fused vehicle fields so `veh_state` and `nav_state` do not overwrite each other in the coalescing telemetry slot. Outside navigation or when location status is `UNAVAILABLE`, `STALE`, or `NO_PERMISSION`, standalone `veh_state` messages are pushed.
- **Acceleration Methodology & Limitations:** Signed longitudinal acceleration (`acc_mps2`, `m/s²`) is derived strictly from horizontal GPS speed changes over monotonic elapsed time (`dt >= 200 ms`, `dt <= 5000 ms`, EMA smoothed, spike-clamped to `[-12.0, +12.0] m/s²`, with conservative Haversine distance fallback only when GPS `Location.speed` is absent). Phone IMU / raw accelerometer axes are never used because phone orientation inside a vehicle is arbitrary. Consequently, acceleration lags instantaneous pedal input slightly (smoothed over ~250–750 ms) and reads `0.0` during stationary GPS drift (`speed < 0.35 m/s` snapped stationary; movement latched at `>= 0.50 m/s`).

### 9.2 Additive Fields on `"nav_state"`

Backward-compatible additive fields included inside `"p"` of `nav_state` alongside Day 3 / Day 6C.1 fields:

| Key | Type | Unit / Values | Description |
|---|---|---|---|
| `spd_mps` | `float?` | `m/s` | Filtered vehicle horizontal speed |
| `acc_mps2` | `float?` | `m/s²` | Signed longitudinal acceleration (`+` accelerating, `-` braking) |
| `hacc_m` | `float?` | `m` | Horizontal GPS accuracy radius (meters) |
| `src` | `string?` | `REAL_GPS` / `SIMULATED` / `NONE` | Active location source |
| `mov` | `boolean?` | `bool` | Stationary drift-filtered moving flag |
| `loc_stat` | `string?` | `ACTIVE` / `STALE` / `UNAVAILABLE` / `NO_PERMISSION` | Current location health |
| `fix_ms` | `long?` | epoch ms | Original location fix timestamp |

### 9.3 Dedicated Vehicle Message (`"t": "veh_state"`) & `"GET_VEHICLE"` Command

| Key | Type | Unit / Description |
|---|---|---|
| `trk` | `string` | Tracking mode: `IDLE`, `NAVIGATING_REAL_GPS`, `NAVIGATING_SIMULATED`, `DASHBOARD_TRACKING_REAL_GPS` |
| `stat` | `string` | Status: `ACTIVE`, `STALE`, `UNAVAILABLE`, `NO_PERMISSION` |
| `src` | `string` | Source: `REAL_GPS`, `SIMULATED`, `NONE` |
| `perm` | `boolean` | Runtime Android location permission granted |
| `gps` | `boolean` | Android location/GPS provider currently available |
| `vld` | `boolean` | Coordinates passed finite/range/accuracy checks (including valid `(0.0, lon)` / `(lat, 0.0)`) |
| `frsh` | `boolean` | True when monotonic fix age `<= 5000 ms` |
| `mov` | `boolean?` | Moving state after stationary drift suppression |
| `nav` | `boolean` | Whether turn-by-turn navigation is active |
| `sid`, `rid`, `rev` | `string?/int?` | Active session/route identity when navigating |
| `rtot_m`, `rtrav_m`, `rdist_m`, `rprog` | `double?/float?` | Route progress snapshot when navigating |
| `lat`, `lon` | `double?` | WGS84 coordinates (null if invalid/unavailable) |
| `spd_mps`, `spd_kmh` | `float?` | Instantaneous speed (`m/s` and `km/h`) |
| `acc_mps2` | `float?` | Signed longitudinal acceleration (`m/s²`) |
| `brg` | `float?` | Bearing degrees (`0..360`) |
| `hacc_m`, `sacc_mps`, `bacc_deg` | `float?` | Provider horizontal, speed, and bearing accuracies |
| `fix_ms` | `long?` | Fix UTC timestamp (ms) |
| `age_ms` | `long?` | Monotonic elapsed age at emission (ms) |
| `ts_ms` | `long` | Emission UTC timestamp (ms) |

**On-Demand Command:** `{"cmd": "GET_VEHICLE", "args": {}}` returns `cmd_res` (`status: "OK"`, `data` containing `trk`, `stat`, `src`) and immediately pushes a fresh `veh_state` snapshot.

### 9.4 Representative JSON Fixtures (All 8 Lifecycle Scenarios)

#### Fixture 1 — Real Tracking Without Navigation (`"t": "veh_state"`)
```json
{
  "v": 1,
  "id": 201,
  "t": "veh_state",
  "p": {
    "trk": "DASHBOARD_TRACKING_REAL_GPS",
    "stat": "ACTIVE",
    "src": "REAL_GPS",
    "perm": true,
    "gps": true,
    "vld": true,
    "frsh": true,
    "mov": true,
    "nav": false,
    "lat": 37.774929,
    "lon": -122.419416,
    "spd_mps": 11.4,
    "spd_kmh": 41.04,
    "acc_mps2": 0.42,
    "brg": 88.5,
    "hacc_m": 4.2,
    "fix_ms": 1733200001000,
    "age_ms": 120,
    "ts_ms": 1733200001120
  }
}
```

#### Fixture 2 — Active Navigation With Fused Vehicle Telemetry (`"t": "nav_state"`)
```json
{
  "v": 1,
  "id": 202,
  "t": "nav_state",
  "p": {
    "act": true,
    "sim": false,
    "sid": "nav-1733200050000-2",
    "rid": "route-rev1",
    "rev": 1,
    "dst": "Market St & 5th",
    "mt": "turn",
    "mm": "right",
    "rd": "Market St",
    "ins": "Turn right onto Market St",
    "rtot_m": 2450.0,
    "rtrav_m": 612.5,
    "rprog": 0.25,
    "rdist_m": 1837.5,
    "rdur_s": 195.0,
    "lat": 37.78124,
    "lon": -122.40631,
    "brg": 45.0,
    "spd_kmh": 48.6,
    "spd_mps": 13.5,
    "acc_mps2": 0.15,
    "hacc_m": 3.8,
    "src": "REAL_GPS",
    "mov": true,
    "loc_stat": "ACTIVE",
    "fix_ms": 1733200080000,
    "ts_ms": 1733200080040
  }
}
```

#### Fixture 3 — Simulated Acceleration (`"t": "nav_state"`)
```json
{
  "v": 1,
  "id": 203,
  "t": "nav_state",
  "p": {
    "act": true,
    "sim": true,
    "sid": "nav-1733200100000-3",
    "rid": "route-rev1",
    "rev": 1,
    "rtot_m": 3200.0,
    "rtrav_m": 95.0,
    "rprog": 0.0297,
    "rdist_m": 3105.0,
    "lat": 37.7751,
    "lon": -122.4188,
    "brg": 90.0,
    "spd_kmh": 28.8,
    "spd_mps": 8.0,
    "acc_mps2": 2.4,
    "hacc_m": 3.0,
    "src": "SIMULATED",
    "mov": true,
    "loc_stat": "ACTIVE",
    "fix_ms": 1733200105000,
    "ts_ms": 1733200105010
  }
}
```

#### Fixture 4 — Simulated Braking (`"t": "nav_state"`)
```json
{
  "v": 1,
  "id": 204,
  "t": "nav_state",
  "p": {
    "act": true,
    "sim": true,
    "sid": "nav-1733200100000-3",
    "rid": "route-rev1",
    "rev": 1,
    "rtot_m": 3200.0,
    "rtrav_m": 1540.0,
    "rprog": 0.48125,
    "rdist_m": 1660.0,
    "lat": 37.7789,
    "lon": -122.4041,
    "brg": 90.0,
    "spd_kmh": 18.0,
    "spd_mps": 5.0,
    "acc_mps2": -3.1,
    "hacc_m": 3.0,
    "src": "SIMULATED",
    "mov": true,
    "loc_stat": "ACTIVE",
    "fix_ms": 1733200160000,
    "ts_ms": 1733200160010
  }
}
```

#### Fixture 5 — Stationary Vehicle (`"t": "veh_state"`)
```json
{
  "v": 1,
  "id": 205,
  "t": "veh_state",
  "p": {
    "trk": "DASHBOARD_TRACKING_REAL_GPS",
    "stat": "ACTIVE",
    "src": "REAL_GPS",
    "perm": true,
    "gps": true,
    "vld": true,
    "frsh": true,
    "mov": false,
    "nav": false,
    "lat": 37.7749,
    "lon": -122.4194,
    "spd_mps": 0.0,
    "spd_kmh": 0.0,
    "acc_mps2": 0.0,
    "brg": 88.0,
    "hacc_m": 4.5,
    "fix_ms": 1733200200000,
    "age_ms": 90,
    "ts_ms": 1733200200090
  }
}
```

#### Fixture 6 — GPS Unavailable (`"t": "veh_state"`)
```json
{
  "v": 1,
  "id": 206,
  "t": "veh_state",
  "p": {
    "trk": "DASHBOARD_TRACKING_REAL_GPS",
    "stat": "UNAVAILABLE",
    "src": "NONE",
    "perm": true,
    "gps": false,
    "vld": false,
    "frsh": false,
    "nav": false,
    "ts_ms": 1733200250000
  }
}
```

#### Fixture 7 — Stale Location (`"t": "veh_state"`)
```json
{
  "v": 1,
  "id": 207,
  "t": "veh_state",
  "p": {
    "trk": "DASHBOARD_TRACKING_REAL_GPS",
    "stat": "STALE",
    "src": "REAL_GPS",
    "perm": true,
    "gps": true,
    "vld": true,
    "frsh": false,
    "mov": false,
    "nav": false,
    "lat": 37.7749,
    "lon": -122.4194,
    "spd_mps": 0.0,
    "spd_kmh": 0.0,
    "acc_mps2": 0.0,
    "hacc_m": 6.0,
    "fix_ms": 1733200290000,
    "age_ms": 6200,
    "ts_ms": 1733200296200
  }
}
```

#### Fixture 8 — Navigation Cancelled While Dashboard Tracking Remains Active
1. Navigation ends and clears active guidance & route (`nav_state` `act: false` + `route_clear`):
```json
{
  "v": 1,
  "id": 208,
  "t": "route_clear",
  "p": {
    "sid": "nav-1733200050000-2",
    "reason": "NAV_ENDED_OR_CANCELED",
    "ts_ms": 1733200310000
  }
}
```
2. `VisteonLocationTracker` immediately resumes real dashboard-only GPS tracking and emits `veh_state` (`nav: false`, `trk: "DASHBOARD_TRACKING_REAL_GPS"`):
```json
{
  "v": 1,
  "id": 209,
  "t": "veh_state",
  "p": {
    "trk": "DASHBOARD_TRACKING_REAL_GPS",
    "stat": "ACTIVE",
    "src": "REAL_GPS",
    "perm": true,
    "gps": true,
    "vld": true,
    "frsh": true,
    "mov": true,
    "nav": false,
    "lat": 37.78201,
    "lon": -122.40512,
    "spd_mps": 9.2,
    "spd_kmh": 33.12,
    "acc_mps2": -0.35,
    "brg": 44.0,
    "hacc_m": 4.0,
    "fix_ms": 1733200310500,
    "age_ms": 80,
    "ts_ms": 1733200310580
  }
}
```

---

## 10. Day 6C.4 Consolidated Contract & Fixtures Reference

The complete, unified Raspberry Pi protocol contract (including `"dev_info"` capability & availability exchange sent on initial connection, additive `"man_id"` maneuver transition identity on `"nav_state"`, `"GET_CAPABILITIES"` and `"GET_SYNC"` commands, and receiver state-machine requirements) is maintained in:
- **[VISTEON_DASHBOARD_INTEGRATION.md](VISTEON_DASHBOARD_INTEGRATION.md)** (authoritative reference for both Classic RFCOMM and BLE GATT)
- **[protocol-fixtures/](protocol-fixtures/)** (machine-readable validated JSON integration fixtures)
