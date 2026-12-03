# Visteon Raspberry Pi Dashboard — Complete Integration Guide (Protocol `v: 1`)

This document is the **single authoritative Android-to-Dashboard interface specification** consolidating Bluetooth Classic RFCOMM, BLE GATT, capability negotiation, navigation telemetry, route geometry transfer, continuous vehicle location/speed/acceleration telemetry, variable-speed simulation, media playback & artwork transfer, notifications/call alerts, command execution, queue guarantees, and receiver requirements.

Transport framing overlays in [VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md](VISTEON_BLUETOOTH_CLASSIC_PROTOCOL.md) and [VISTEON_ESP32_BLE_PROTOCOL.md](VISTEON_ESP32_BLE_PROTOCOL.md) defer to the schemas and rules below.

---

## A. System Architecture

- **Android Host (`VisteonCommCoordinator`):**
  - Authoritative navigation engine (MapLibre Navigation SDK + Valhalla routing + `VisteonNavigationBridge`).
  - Authoritative vehicle kinematics (`VehicleDynamicsProcessor`, `VisteonLocationTracker`, `VariableSpeedRouteSimulator`).
  - Media (`MediaSessionManager` + `VisteonMediaManager`) and Notification (`NotificationListenerService` + `VisteonNotificationManager`) host.
  - Enforces device authorization (`AuthorizedDeviceStore`), privacy filtering (`NotificationPrivacyFilter`), foreground service (`VisteonBleService`, `connectedDevice|location`), and outbound queue scheduling.
- **Raspberry Pi 4 / ESP32 Dashboard Client (Receiver / UI Renderer):**
  - Connects as RFCOMM or BLE GATT client to the authorized Android host (never recalculates routes, ETFs, or acceleration).
  - Renders MapLibre GL map, committed `polyline6` route (split into traveled + remaining segments), interpolated vehicle marker, speedometer/accelerometer widgets, maneuver/lane/roundabout cards, media + artwork panel, and priority-sorted call/message overlays.
  - Sends validated control & sync commands back to Android and always respects server-authoritative `cmd_res`.
- **Single-Active-Transport Architecture:**
  - Android keeps **only one physical transport active at a time**:
    1. **Primary (Recommended for RPi 4): Bluetooth Classic RFCOMM** (`4096 B` max JSON frame payload, 4-byte big-endian length prefix, up to `1800 B` raw route/artwork chunks).
    2. **Alternative / Embedded: BLE GATT** (`1024 B` max JSON message size, 6-byte binary packet header, MTU `23`..`247`, up to `450 B` raw route/artwork chunks).

---

## B. Connection Setup, Discovery, Capabilities & Initial Synchronization

### 1. Exact Reserved Service & Characteristic UUIDs (Immutable)

| Transport | Identifier | Exact Value |
|---|---|---|
| **Classic RFCOMM** | Service Name | `"VisteonDashboardRFCOMM"` |
| **Classic RFCOMM** | Service UUID (Secure RFCOMM, no insecure fallback) | `7a541001-5649-5354-454f-4e5246430001` |
| **BLE GATT** | Custom Service UUID | `7a540001-5649-5354-454f-4e424c450001` |
| **BLE GATT** | Telemetry Write Char (`Phone -> Dashboard`) | `7a540002-5649-5354-454f-4e424c450001` |
| **BLE GATT** | Command Notify Char (`Dashboard -> Phone`) | `7a540003-5649-5354-454f-4e424c450001` |
| **BLE GATT** | Command Result Write Char (`Phone -> Dashboard`) | `7a540004-5649-5354-454f-4e424c450001` |
| **BLE GATT** | Device Info / Capabilities Read Char | `7a540005-5649-5354-454f-4e424c450001` |
| **BLE GATT** | Standard CCCD Descriptor | `00002902-0000-1000-8000-00805f9b34fb` |

### 2. Wire Framing & Bounds

- **Classic RFCOMM:** `[4-byte uint32 BE length][UTF-8 JSON]`, `1 <= length <= 4096`.
- **BLE GATT:** Each message (`1 <= bytes <= 1024`) is fragmented into ATT packets of size `clamp(mtu - 3, 20, 512)` prefixed by `[v:1][id_hi:1][id_lo:1][chunkIdx:1][chunkCount:1][flags:1]` (`flags`: `0x01=START`, `0x02=END`, `MAX_CHUNKS=128`, `MAX_INFLIGHT_ASSEMBLIES=4`, `REASSEMBLY_TIMEOUT_MS=5000`).

### 3. Connection, Reconnection & Capability Exchange

- Android connects only to user-authorized (`AuthorizedDeviceStore`) and bonded devices.
- Auto-reconnect uses bounded exponential backoff (`MAX_RECONNECT_ATTEMPTS = 3`, base `2000 ms`: `2s -> 4s -> 8s`) on unexpected drops after an established session. Manual disconnect cancels auto-reconnect immediately.
- On `READY` (`onTransportReady`), Android resets deduplication caches (`id` window = `64`), preserves any active phone navigation session unaffected by disconnect, authorizes standalone `VisteonLocationTracker` if enabled, and runs **Initial State Synchronization** (`performFullStateSync`) in order without restarting nav/media/GPS/sim:
  1. `"dev_info"` (`Priority.CONTROL`): protocol version (`proto_v = 1`), active transport (`tx`), MTU/size caps, supported capabilities (`caps` — permanent host feature support), supported `msg_types`, `cmds`, `res_cmds`, and live runtime availability/permission flags (`avail`).
  2. `"nav_state"`: current guidance snapshot (or `act: false` idle).
  3. `"veh_state"`: current vehicle location, speed, signed acceleration, freshness, and tracking mode (`trk`).
  4. `"route_meta"` -> `"route_chunk"*` -> `"route_end"` if an active route exists; otherwise `"route_clear"` (`reason: "SESSION_READY_IDLE"`).
  5. `"media_state"` + active notification snapshot `"notif_state"` (excluding expired alerts).
  6. `"artwork_meta"` -> `"artwork_chunk"*` -> `"artwork_end"` if `artworkAvailable == true`.
- Dashboard may re-request capabilities or full resync anytime via `GET_CAPABILITIES` or `GET_SYNC`.

---

## C. Complete Message Reference (`v: 1`)

Every JSON message uses the outer envelope:
`{ "v": 1, "id": <uint16 1..65535>, "t": "<msg_type>", "p": { ... } }`

All distances are in **meters (`m`)**, durations in **seconds (`s`)** or **milliseconds (`ms`)**, speeds in **`m/s`** (or **`km/h`** where suffixed `_kmh`), accelerations in **`m/s²`**, angles in **degrees (`0..360`)**, coordinates in **WGS84 decimal degrees (`lat`, `lon`)**, epoch timestamps in **UTC ms (`ts_ms`, `fix_ms`, `eta_ms`, `exp_ms`)**, and monotonic clocks in **Android `elapsedRealtime()` ms (`pos_ts`)** / age durations (`age_ms`). Missing/unavailable values are serialized explicitly as JSON `null` — never zero-substituted.

### 1. `"dev_info"` — Capabilities & Availability

- **Payload `p`:**
  - `device_id` (`string?`), `model` (`string?`), `fw` (`string?`), `proto_v` (`int`, `1`), `tx` (`string?`: `"BLUETOOTH_CLASSIC_RFCOMM"` | `"BLE_GATT"`)
  - `max_mtu` (`int?`), `max_msg` (`int?`: `1024`), `max_rfcomm` (`int?`: `4096`), `max_art_bytes` (`int?`: `24576`), `max_rte_chunk` (`int?`: `450` BLE / `1800` RFCOMM), `max_art_chunk` (`int?`: `450` BLE / `1800` RFCOMM), `telem_ms` (`long?`: `250`)
  - `caps` (`string[]`): static supported capabilities (`["nav","route","veh","sim","sim_scenarios","media","art","notif","call_alert"]`)
  - `msg_types` (`string[]`): all 14 outbound message types
  - `cmds` (`string[]`): all supported commands
  - `res_cmds` (`string[]`): reserved Day 5B commands (`["CALL_ANSWER","CALL_DECLINE","CALL_END"]`)
  - `avail` (`object?`): transient runtime availability (`perm_loc`, `perm_notif`, `gps_avail`, `nav_act`, `trk_en`, `sim_en`, `media_act`, `bt_ready`)
  - `ts_ms` (`long?`)

### 2. `"nav_state"` — Turn-by-Turn Navigation & Fused Motion

Authoritative for active navigation guidance, route identity/progress, maneuver animations (`man_id`), and fused motion during valid active navigation:
- Required: `act` (`bool`), `sim` (`bool`), `ts_ms` (`long`)
- Session/Route: `sid` (`string?`), `rid` (`string?`), `rev` (`int?`), `dst` (`string?`), `dlat` (`double?`), `dlon` (`double?`)
- Maneuver & Lanes: `man_id` (`string?` stable transition key `L{leg}-S{step}:{type}:{mod}[:E{exit}]`), `mt` (`string?`), `mm` (`string?`), `rext` (`int?`), `lanes` (`[{ind: string[], valid: bool?, act: bool?, v_ind: string?}]?`), `rd` (`string?`), `ins` (`string?`)
- State flags: `rrt` (`bool`), `arr` (`bool`), `mute` (`bool?`)
- Progress & ETA: `sdist_m` (`double?`), `sdist_txt` (`string?`), `rtot_m` (`double?`), `rtrav_m` (`double?`), `rprog` (`float? 0..1`), `rdist_m` (`double?`), `rdist_txt` (`string?`), `rdur_s` (`double?`), `rdur_txt` (`string?`), `eta_ms` (`long?`), `eta_txt` (`string?`)
- Fused Vehicle Motion: `lat` (`double?`), `lon` (`double?`), `brg` (`float?`), `spd_kmh` (`float?`), `spd_mps` (`float?`), `acc_mps2` (`float?`), `hacc_m` (`float?`), `src` (`"NONE"|"REAL_GPS"|"SIMULATED"`), `mov` (`bool?`), `loc_stat` (`"ACTIVE"|"STALE"|"UNAVAILABLE"|"NO_PERMISSION"`), `fix_ms` (`long?`), `slim_kmh` (`float?`), `slim_src` (`"UNKNOWN"|"ROUTE_ANNOTATION"|"SIMULATED"`), `slim_vld` (`bool?`)

### 3. `"veh_state"` — Dedicated Vehicle Location & Kinematics

Authoritative outside navigation (`nav: false`), during location errors (`STALE`, `UNAVAILABLE`, `NO_PERMISSION`), and on `GET_VEHICLE`:
- `trk` (`"IDLE"|"NAVIGATING_REAL_GPS"|"NAVIGATING_SIMULATED"|"DASHBOARD_TRACKING_REAL_GPS"`)
- `stat` (`"UNAVAILABLE"|"NO_PERMISSION"|"ACTIVE"|"STALE"`)
- `src` (`"NONE"|"REAL_GPS"|"SIMULATED"`)
- Flags: `perm` (`bool`), `gps` (`bool`), `vld` (`bool`), `frsh` (`bool`), `mov` (`bool?`), `nav` (`bool`)
- Route context (nullable outside nav): `sid`, `rid`, `rev`, `rtot_m`, `rtrav_m`, `rdist_m`, `rprog`
- Kinematics & Speed Limit: `lat`, `lon`, `spd_mps`, `spd_kmh`, `acc_mps2`, `brg`, `hacc_m`, `sacc_mps`, `bacc_deg`, `fix_ms`, `age_ms`, `slim_kmh`, `slim_src`, `slim_vld`, `ts_ms`

### 4. Route Messages: `"route_meta"`, `"route_chunk"`, `"route_end"`, `"route_clear"`

- **`route_meta`**: `sid`, `rid`, `rev`, `enc` (`"polyline6"`), `prec` (`6`), `bytes`, `chunks`, `chunk_bytes`, `sha256` (64-hex SHA-256 of UTF-8 polyline6), `dist_m`, `dur_s`, `olat`, `olon`, `dlat`, `dlon`, `dst`, `sim`, `ts_ms`.
- **`route_chunk`**: `sid`, `rid`, `rev`, `seq` (`0..tot-1`), `tot`, `d` (Base64 UTF-8 slice).
- **`route_end`**: `sid`, `rid`, `rev`, `status` (`"COMPLETE"|"CANCELED"|"SUPERSEDED"|"ERROR"`), `chunks_sent`, `ts_ms`.
- **`route_clear`**: `sid` (`string?`), `reason` (`string`), `ts_ms`.

### 5. Media & Artwork: `"media_state"`, `"artwork_meta"`, `"artwork_chunk"`, `"artwork_end"`

- **`media_state`**: `perm`, `act`, `pkg`, `app`, `title`, `artist`, `album`, `state` (`"NONE"|"PLAYING"|"PAUSED"|"BUFFERING"|"STOPPED"|"ERROR"`), `pos_ms`, `dur_ms`, `spd`, `pos_ts` (monotonic ms), `acts` (`{play,pause,next,prev,seek}`), `vol`, `max_vol`, `art`, `art_id`, `ts_ms`.
- **`artwork_meta`**: `art_id`, `mime` (`"image/jpeg"`), `bytes` (`<= 24576`), `w`, `h`, `chunks`, `chunk_bytes`, `sha256`.
- **`artwork_chunk`**: `art_id`, `seq`, `tot`, `d` (Base64 JPEG slice).
- **`artwork_end`**: `art_id`, `status` (`"COMPLETE"|"CANCELED"|"ERROR"`), `chunks_sent`.

### 6. Notifications & Call Alerts: `"notif_event"`, `"notif_state"`

- **`notif_event`**: `eid`, `op` (`"POST"|"UPDATE"|"REMOVE"`), `type` (`"INCOMING_CALL"|"MESSAGE"|"CALL_ENDED"|"CALL_CLEARED"`), `prio` (`"HIGH_CALL"|"NORMAL_MESSAGE"`), `cat` (`"PHONE_CALL"|"SMS"|"WHATSAPP"|"INSTAGRAM"`), `pkg`, `app`, `sender`, `preview`, `grp`, `call_state`, `snd` (`"CHIME"|"SILENT"`), `priv` (`"SENDER_AND_PREVIEW"|"SENDER_ONLY"|"APP_ONLY"`), `sim`, `ts_ms`, `exp_ms`, `ttl_ms`.
- **`notif_state`**: `perm`, `dnd`, `snd`, `priv`, `call` (`BleNotificationEventPayload?`), `msg` (`BleNotificationEventPayload?`), `ts_ms`.

### 7. Commands & Results: `"cmd"`, `"cmd_res"`

- **`cmd`**: `p = { "cmd": "<NAME>", "args": { "<k>": "<v>" } }`.
- **`cmd_res`**: `p = { "req_id": <int>, "cmd": "<NAME>", "ok": <bool>, "code": "<STATUS>", "msg": "<text>", "nav": <nav?>, "media": <media?>, "dev_info": <dev_info?>, "data": { ... } }`.
- Error / Status Codes: `OK`, `INVALID_STATE`, `UNSUPPORTED_COMMAND`, `UNKNOWN_COMMAND`, `DUPLICATE_COMMAND`, `UNAUTHORIZED`, `MALFORMED_REQUEST`.

---

## D. Command Reference

Every command requires an authorized source, valid JSON schema, and unique `id` within the 64-command duplicate window (`DUPLICATE_COMMAND` otherwise). Command results distinguish **dispatch** (`ok: true`) from **confirmed state change** (`confirmed_state_changed` in `data` or reactive telemetry follow-up).

| Command | Args | Preconditions / Behavior | Result Payload / Error Codes |
|---|---|---|---|
| `PING` | optional `t0` | Always allowed | `OK`, `pong`, `data.proto_v`, `data.nav_active`, `data.host_ts_ms`, `data.echo_t0` |
| `GET_CAPABILITIES` | `{}` | Always allowed | `OK`, populates `dev_info` and pushes `dev_info` over transport |
| `GET_SYNC` | `{}` | Active ready transport | `OK` / `INVALID_STATE`, triggers non-disruptive `performFullStateSync` |
| `GET_NAV` | `{}` | Always allowed | `OK`, populates `cmd_res.nav` and pushes `nav_state` |
| `GET_ROUTE` | `{}` | Always allowed | `OK`, restarts active route chunk transfer or emits `route_clear` |
| `GET_VEHICLE` | `{}` | Always allowed | `OK`, pushes immediate `veh_state` snapshot |
| `MUTE_NAV` / `UNMUTE_NAV` | `{}` | Active navigation view | `OK` / `INVALID_STATE` when inactive or view detached |
| `STOP_NAV` | `{}` | Active navigation view | `OK` / `INVALID_STATE`; triggers `route_clear` + returns to dashboard tracking |
| `MEDIA_GET_STATE` | `{}` | Notification access optional | `OK`, populates `cmd_res.media` + triggers `media_state` + artwork if needed |
| `MEDIA_PLAY` / `PAUSE` / `NEXT` / `PREV` | `{}` | Active media session & action | `OK` or `INVALID_STATE` / `UNSUPPORTED_COMMAND` |
| `MEDIA_SEEK` | `pos_ms` (`>= 0`) | Active seekable session | `MALFORMED_REQUEST` if missing/negative; else `OK` or `INVALID_STATE` |
| `MEDIA_VOLUME_UP` / `VOLUME_DOWN` | `{}` | Audio manager available | `OK` with updated `vol`/`max_vol` |
| `MEDIA_SET_VOLUME` | `vol` (`int`) | Audio manager available | `MALFORMED_REQUEST` if non-int; clamps safely `0..max_vol` |
| `CALL_ANSWER`, `CALL_DECLINE`, `CALL_END` | `{}` | **Reserved for Day 5B** | Always fails cleanly with `UNSUPPORTED_COMMAND` |

---

## E. Route Rendering Contract

1. **Decoding:** Decode Base64 chunks (`seq = 0..tot-1`), verify `sum(bytes) == route_meta.bytes` and `sha256 == route_meta.sha256`, UTF-8 decode, and parse **Google Polyline with precision `6` (`1e-6` degrees)** returning **`(latitude, longitude)`** pairs (`lat` then `lon`; MapLibre GL / GeoJSON expects `[lon, lat]`).
2. **Identity & Superseding:** Track committed route by `(sid, rid, rev)`. Discard any `route_meta` with `rev < latest_rev` for the same `sid`. Discard chunks belonging to an older/different `(sid, rid, rev)`.
3. **Completed vs Remaining Split:** Using `(rtrav_m, rtot_m, rprog)` and live `(lat, lon)` from `nav_state` (only when `nav_state.sid/rid/rev` matches the committed route), snap/project along cumulative polyline distances to draw distinct completed vs remaining polylines.
4. **Rerouting & Clearing:** On reroute, `rev` increments (`rrt: true` until ready, then new `route_meta` with `rev + 1`). Immediately clear drawn route geometry on `route_clear` or `nav_state.act == false`.
5. **Resumption & Reconnect:** Returning Home inside Android preserves `(sid, rid, rev)` without regenerating the route. Reconnecting triggers automatic `route_meta -> chunks -> route_end` transfer (or `route_clear` if ended).

---

## F. Live Tracking, Simulation & Authoritative Precedence

- **Overlap Rule:** During active navigation (`nav_state.act == true`) while `loc_stat == "ACTIVE"`, **`nav_state` is authoritative** for position, heading, speed (`spd_mps`/`spd_kmh`), and acceleration (`acc_mps2`) so `nav_state` and `veh_state` never compete for the coalesced telemetry slot. Outside navigation (`nav: false`) or during `STALE`/`UNAVAILABLE`/`NO_PERMISSION`, **`veh_state` is authoritative**.
- **Real vs Simulated:** Explicitly check `src` (`"REAL_GPS"` vs `"SIMULATED"`) and `trk`. Render distinct visual indicator/badge when simulated.
- **Speed & Acceleration:** Use `spd_mps` (`km/h = spd_mps * 3.6`, or `spd_kmh`) for speedometer and signed `acc_mps2` (`+` throttle, `-` braking) for acceleration bar/analytics. Respect `mov == false` by clamping jittered marker drift near zero.
- **Accuracy & Freshness:** Check `loc_stat == "ACTIVE"` (`vld && frsh`, `hacc_m` accuracy circle) before plotting GPS lock as active. Treat `age_ms > 5000` or `STALE`/`UNAVAILABLE`/`NO_PERMISSION` with an explicit degraded/no-GPS indicator.
- **Marker Interpolation:** Use monotonic dead-reckoning animation bounded to `<= 300 ms` toward the newest `(lat, lon, brg)` without extrapolating blindly past `STALE`.
- **Speed Limit & Driving Event Detection (Dashboard-Side):**
  - Android audits `routeProgress.currentLegAnnotation.maxSpeed` during real navigation: when missing/unknown (typical for OSRM Valhalla responses), `slim_kmh = null`, `slim_src = "UNKNOWN"`, `slim_vld = false`. Real road limits are reported strictly with `slim_src = "ROUTE_ANNOTATION"`; simulated limits during Developer demonstrations use `slim_src = "SIMULATED"` and never masquerade as real road limits.
  - Developer Mode driving event demos (Overspeed `60 -> 90 km/h`, Harsh Braking `-5.0 m/s²`, Harsh Acceleration `+3.5 m/s²`, Stop-and-Go, GPS Loss & Recovery) drive the exact same single `VariableSpeedRouteSimulator` and telemetry pipeline. The Raspberry Pi dashboard independently evaluates overspeeding, harsh braking, and harsh acceleration from `spd_kmh`, `acc_mps2`, `slim_kmh`, `slim_src`, and `slim_vld`.

---

## G. Media & Notifications Contract

- **Playback Extrapolation:** When `state == "PLAYING"`, compute UI elapsed position on RPi as:
  `elapsed = clamp(pos_ms + (local_mono_now_ms - mono_at_receipt_ms) * (spd ?: 1.0), 0, dur_ms)` — never subtract RPi wall clock from Android `pos_ts` (clocks are independent!).
- **Artwork Reassembly:** Buffer chunks per `art_id`, abort immediately on `artwork_end.status != "COMPLETE"` or newer `art_id`, verify byte size + `sha256`, and clear artwork when `art == false` or `act == false`.
- **Notifications & Calls:** Display `notif_state.call` (ringing call) with higher visual priority than `notif_state.msg`. Do not discard arriving `msg` when `call` is active. Hide notifications once `REMOVE` arrives, `ts_ms + remainingTtl <= now` (track countdown from receipt `ttl_ms`), or `state == NO_PERMISSION`. Respect privacy mode: `sender` / `preview` / `grp` are already nulled by Android before transmission.

---

## H. Receiver Implementation & Reliability Requirements

- **Queue Priorities (`CONTROL > TELEMETRY > NOTIFICATION > ROUTE > ARTWORK`):** Urgent controls, `dev_info`, telemetry, and call alerts preempt bulk `ROUTE`/`ARTWORK` chunks while protecting started multi-packet BLE ATT groups from mid-message tearing or interleaving.
- **Bounded Memory & Rejection:** Enforce `MAX_CHUNKS <= 128`, `MAX_INFLIGHT_ASSEMBLIES <= 4`, duplicate message `id` ring buffer (`64`), strict SHA-256 verification before committing routes/artwork, `5000 ms` reassembly timeout, and explicit rejection of oversized, truncated, out-of-range sequence, or malformed JSON payloads without crashing the socket/GATT reader loop.

---

## I. Known Limitations & Hardware Verification Status

- **Android OS Restrictions:** Standalone dashboard GPS tracking without navigation relies on `VisteonBleService` (`connectedDevice|location`); OEM battery-optimization / background location kills may still pause updates if the user force-stops the app or revokes runtime location permission (`stat: "NO_PERMISSION"`).
- **GPS-Derived Acceleration:** `acc_mps2` is derived strictly from horizontal GPS speed deltas (never raw phone accelerometer axes), introducing a ~250–750 ms smoothing lag relative to instant pedal input and zeroing below `0.35 m/s` stationary noise.
- **Unverified Over Physical Link:** All multi-subsystem codecs, framing, fragmentation, queue atomicity, and loopback verification have been validated via JVM tests and local debug loopback harnesses; **end-to-end physical RF throughput/latency, MTU negotiation behavior with target BlueZ/ESP32 stacks, and live road latency remain pending hardware verification**.
- **Day 5B Reserved:** `CALL_ANSWER`, `CALL_DECLINE`, `CALL_END`, and HFP/speakerphone routing are intentionally reserved (`UNSUPPORTED_COMMAND`).
