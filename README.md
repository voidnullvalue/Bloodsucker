# Bloodsucker Android

A native Material 3 smart-home client for the MQTT broker at
`tcp://192.168.88.14:1883`. It continuously discovers WLED lights, locally
bridged TP-Link Kasa/KL125 lights, Govee BLE sensors, weather, Matter endpoints,
gateway switches, Wake-on-LAN devices, the explicit ESPHome Geo Lamp, the
explicit H801 projector, and local MQTT garage doors.

## Build

```sh
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Current development version: **0.2.1** (version code 17).

The broker URI can be changed from Settings. MQTT connectivity is managed for
the application process lifetime: default-network changes retire stale sockets
and trigger immediate reconnects, foregrounding wakes a worker in retry backoff,
and unanswered MQTT heartbeats force half-open sockets to be replaced. The UI
shows a reconnecting state rather than a terminal disconnected state. Device
state is rebuilt from retained messages, and the installation ID, aliases,
rooms, and favorites are stored in local preferences.

On every new connection or reconnect the app subscribes to the Geo Lamp's exact
retained state (`geo-lamp/light/state`) and availability (`geo-lamp/status`)
topics and then the H801 projector's exact state/availability topics before it
subscribes to the wildcard `#`. ESPHome discovery announcements, WLED and Kasa
status/state, gateway switch state and Matter power are also requested before
the wildcard so commonly controlled devices are not stuck behind unrelated
retained telemetry. The wildcard remains subscribed for future/unknown
discovery. The dashboard opens immediately, and gateway-advertised new device
cards are seeded from the topic snapshot before optional per-node effects and
maintenance catalogs finish loading.

## Version notes

### 0.2.1 (version code 17)

- Keeps one idempotent MQTT worker per connection, reconnects immediately on
  Android default-network transitions and activity foregrounding, bounds TCP/TLS
  connection attempts, and replaces sockets that miss their MQTT PINGRESP deadline.
- Removes the terminal broker-disconnected UI state. The broker indicator is
  status-only; it reports reconnecting while the client recovers automatically.
- Adds loopback-broker tests for idempotent connect, immediate network-triggered
  reconnect, and recovery from a half-open socket.

### 0.1.13 (version code 14)

- Adds the native MQTT H801 projector as one explicit typed device. RGB and
  white lights, the motor, and the control mode are independent reported
  channels; the panel shows the firmware-reported mode and the current owner
  (this app through the native ESPHome firmware in Manual, or the LedFx/E1.31
  stream). The RGB colour picker sends an explicit RGB command without any
  gamma conversion.
- Projector state is reported-only. A publish never invents power, brightness,
  colour, speed, or mode. Partial/invalid JSON fields preserve the previous
  value, availability is independent from state, and commands require both
  projector availability and mode newly observed on the current connection,
  not a stale UI/reconnect snapshot. RGB, white, and motor controls require a
  freshly reported Manual mode; mode switching and all-off remain available
  while Streaming or while the mode is unknown.
- Projector commands are serialized in one worker. Slider channels coalesce to
  the newest value, and every queued command is discarded when the connection
  changes or when all-off starts, so stale commands are never replayed.
- All off is a safe serialized sequence: publish `Manual`, wait for the
  firmware to report `Manual` (or abort without sending OFF commands), then send
  motor OFF and both lights OFF. The app never assumes the OFF state locally.
- The H801 device and its exact topics are excluded from gateway/control
  duplicates, and command topics are recognized but never treated as state or
  replayed. The three independent LedFx E1.31 universes `1`, `2`, and `3` are
  preserved; the app only sends native MQTT commands to the firmware.
- Adds parser, command-safety, coalescing, reconnect, availability, dedup and
  regression coverage for the projector, plus priority-subscription wire tests.

### 0.1.12 (version code 13)

- Restores the Kasa KL125 color wheel that shipped in the installed 0.1.11
  build as `KasaColorWheel` in the Kasa panel, then makes it responsive. The
  picker is capped at 240dp and additionally bounded by the card width, any
  finite parent height and 32% of the usable screen height, so the wide Pixel 6
  dp viewport and compact landscape layouts no longer produce an oversized,
  clipped wheel. The brightness and color-temperature sliders, the
  `Apply color` action and the four light preset buttons are unchanged.
- The hue ring (0.13 of the diameter, drawn as 180 two degree arcs) is inset by
  half its stroke, so the stroke, marker and hit-test band all share the same
  centre line and stay inside the canvas. The saturation/brightness square is
  sized by its diagonal so all four corners remain clear of the ring while the
  full 0..100 saturation and 0..100 brightness ranges stay selectable.
- Pointer input uses stable keys with `rememberUpdatedState`, so a drag updates
  the local preview without restarting or cancelling the gesture. The whole
  Kasa panel remains in the scrolling device card, with lower controls reachable
  below the bounded wheel.
- The wheel's geometry and layout policy live in the pure
  `KasaColorWheelGeometry` helper so they can be unit tested on the JVM;
  constants, bounds, corner clearance, hit/marker consistency, and narrow
  portrait, wide 294-density Pixel and landscape sizing are covered by
  `KasaColorWheelGeometryTest`.

### 0.1.6 (version code 7)

- Baseline for this tree: WLED, Kasa, Govee, weather, Matter, gateway switch,
  Wake-on-LAN and ESPHome Geo Lamp discovery over MQTT, plus the retained
  Geo Lamp subscription fix already described above.

## Geo Lamp ESPHome contract

Geo Lamp support is intentionally an explicit allowlist; it never infers a
writable light from arbitrary JSON or from another light-shaped topic.

| Purpose | Topic | Payload |
| --- | --- | --- |
| Identity | `esphome:geo-lamp` | Display name `Geo Lamp`, native ESPHome light |
| State | `geo-lamp/light/state` | `ON`, `OFF`, or partial JSON |
| Command | `geo-lamp/light/command` | Minimal JSON only |
| Availability | `geo-lamp/status` | `online` or `offline` |

State JSON accepts only `state` (`ON`/`OFF`), `brightness` (JSON integer
`0..255`; strings, booleans, fractions, and out-of-range values are rejected),
and `effect` (`None`, `Campfire`, `Candle`, `Turbulent Flame`). Missing,
malformed, or invalid fields preserve the previous value, so a partial update
never invents power or brightness. Availability is applied independently from
state ordering; a retained state message never changes availability or
refreshes its last-seen time. The first retained snapshot has an unknown live
timestamp rather than falsely reporting "Just now".

An explicit offline observation wins over later state updates and stale
retained `online` replay for the current MQTT connection/session. After a new
connection or subscription, the authoritative retained availability snapshot
may recover the lamp to online. Controls require both a live connection and the
latest repository availability, not a stale device snapshot from the UI.

Commands are the smallest valid JSON object for the action:

- Power: `{"state":"ON"}` or `{"state":"OFF"}`
- Brightness: `{"state":"ON","brightness":0..255}` (no effect field)
- Effect: `{"state":"ON","effect":"<allowlisted effect>"}` (no brightness field)

The UI exposes a percentage slider (`0..100`) that rounds to `0..255` and only
publishes when the drag finishes. `Steady illumination` maps to the `None`
effect. Geo commands are queued for a background IO write, and optimistic state
is applied only after that write and local socket flush complete successfully.
With QoS 0 this local flush is the available success boundary; it does not mean
the broker acknowledged the message. A delayed completion is ignored if newer
authoritative MQTT state arrived or the connection changed, and write/flush
failures do not optimistically update the UI. Controls are disabled while the
lamp is offline or the broker is reconnecting.

Gateway snapshots that duplicate any exact Geo Lamp topic are excluded, so the
gateway cannot shadow the native device or expose a generic write path for it.


## H801 projector MQTT contract

The projector is one typed device (`projector:h801`) built only from the exact
contract below. It is not an ESPHome light and is never inferred from another
light-shaped topic. The firmware boots in `Manual` with its outputs off; native
commands interrupt E1.31 output, and motor minimum/boost/smoothing are handled
entirely in firmware.

| Purpose | Topic | Payload |
| --- | --- | --- |
| RGB state | `projector-h801/light/projector_rgb/state` | JSON `state`/`brightness`/`color` |
| RGB command | `projector-h801/light/projector_rgb/command` | JSON, not retained |
| White state | `projector-h801/light/projector_white/state` | JSON `state`/`brightness` |
| White command | `projector-h801/light/projector_white/command` | JSON, not retained |
| Motor state | `projector-h801/fan/projector_motor/state` | `ON`/`OFF` (JSON also accepted) |
| Motor command | `projector-h801/fan/projector_motor/command` | plain `ON`/`OFF` |
| Speed state | `projector-h801/fan/projector_motor/speed_level/state` | `1..100` or JSON `speed_level` |
| Speed command | `projector-h801/fan/projector_motor/speed_level/command` | number `1..100` |
| Mode state | `projector-h801/select/control_mode/state` | `Manual` or `Streaming` |
| Mode command | `projector-h801/select/control_mode/command` | `Manual` or `Streaming` |
| Availability | `projector-h801/status` | `online` or `offline` |

RGB/white state accepts only `state` (`ON`/`OFF`), `brightness` (JSON integer
`0..255`), and RGB `color` (`r`, `g`, `b` JSON integers `0..255`). Invalid,
missing, or partial fields preserve the previous value. A speed of `0` is
reported as the motor being off; speed commands are only ever `1..100` and
Motor OFF is the separate motor command. Commands are minimal JSON (or the
documented mode/number text), are published QoS 0 without the retain flag, and
are never replayed after a reconnect.

All off is serialized: it publishes `Manual`, waits for a Manual report observed
on the current connection (or a current, freshly reported already-Manual state);
a timeout aborts and sends no OFF commands. It then sends plain motor `OFF` and
both lights `{"state":"OFF","transition":0}` so the shutdown is immediate. A
cached Manual value from before a reconnect cannot satisfy the barrier. Slider
commands are coalesced and all older queued commands are dropped when all-off
starts or the connection changes. The app does not optimistically update
projector state. The three independent LedFx universes `1`, `2`, and `3` are
preserved; all-off only uses native firmware commands and never reconfigures
E1.31.

## ESPHome auto-discovery and Air Purifier Lighting

The native Air Purifier Lighting card is separate from the existing Matter fan. It uses `air-purifier/light/state` and `/command`, `air-purifier/ledfx/state` and `/command`, and `air-purifier/status`. It exposes RGB, brightness, effects, E1.31 selection and reported BME680/diagnostic telemetry. Writes require current-session online status and state is reported-only. Exact state/status subscriptions precede wildcard discovery.

Conventional `<node>/<sensor|text_sensor|binary_sensor>/<entity>/state` topics are grouped into a read-only telemetry card by node. ESPHome `esphome/discover/<node>` announcements add identity metadata. Gateway-advertised writable controls remain automatically discovered via `/api/topics`; standard entity paths are grouped by node label. No arbitrary state-shaped topic authorizes a write. Custom command schemas and effect/option lists still require an explicit contract or gateway metadata. Home Assistant is not required.

## Stable device order and availability presentation

Device lists use persistent identity ordering rather than last-seen timestamps. The Home screen lists favorites separately and all remaining devices in stable order. Settings → Device order lets you move devices up or down and reset to the default (favorites first, then stable identity). Explicitly moved devices keep their position across app restarts and temporarily missing devices keep their saved slots; newly discovered devices appear after saved entries.

Device availability retains its presentation grace period; broker connectivity is shown from the live MQTT session. A failed broker session remains in a reconnecting state while the persistent worker retries. Settings diagnostics distinguish an active broker session from an in-progress connection attempt. The dedicated projector link is also tracked independently.

## Global search

Tap the search icon in the top app bar from any tab. Search opens a single list of all discovered devices, including offline devices, with their existing controls. Search matches names and aliases, room names, stable identifiers, device types, control names, measurement labels and available effect names. Multiple terms may match different fields; results retain the saved device order. Clear the query to see all devices or use Back to return to the previous tab. Search does not change device ordering, availability, or command authorization.

## Compact dashboard (0.2.0)

The unified list has global search, category filters, compact power controls, device sheets, and long-press options for pinning, hiding, renaming and quick actions. The arrangement icon opens drag reorder with edge scrolling and accessible move actions. Existing ordering is migrated by physical-device identity. Gateway effect and maintenance catalogs are cached; ambiguous multi-light catalogs are not assigned to the wrong entity. Select and text controls require explicit writable metadata with an exact command topic, and select options must be supplied. The current gateway does not expose all such metadata. Existing native projector safeguards remain in force.

## Garage doors

Bloodsucker discovers **Garage Door** through the existing MQTT wildcard subscription.
Find it under All or Other. Tap the row for position, availability, fault text and
motion controls. Use the device options to rename, assign a room, pin or hide it.
The door has no quick action or power toggle.

### Supervised MSG100 operation

The default `garage` card uses an authenticated local bridge. Get the 32 hexadecimal
characters from the bridge host's private `~/.config/meross/msg100/phone.key` file.
Use **Add garage key** and **Save in Android Keystore** on the phone. Do not send
the key in chat, commit it or use the native Meross key. To revoke access, replace
the phone key on the host, restart the bridge and enroll only trusted phones again.

Use the controls in person. Confirm the door is stationary, visually check its actual
position, keep the path clear and stay within reach of a stop control. Confirm each
individual action. A motor with a single button input may move in either direction.
A controller acknowledgment does not prove that the motor moved. Check the door
before issuing another request. The app has no automatic close or reconnect replay.

| Topic | Behavior |
| --- | --- |
| `garage/availability` | Online or offline, including the bridge's offline will |
| `garage/door/state` | OPEN, CLOSED or UNKNOWN. A temporary magnet cannot establish position. |
| `garage/door/contact` | 0 means magnet detected, 1 means absent. Shown separately. |
| `garage/door/error` | Operation error. An empty payload clears it. |
| `garage/door/set` | Authenticated OPEN or CLOSE, QoS 0, never retained |
| `garage/door/challenge` | Short-lived random challenge, never retained |
| `garage/door/result` | Authenticated receipt matched to the last request, never retained |

For MQTT 3.1.1 the app sends four space-separated fields on the set topic.
They are the uppercase action, current 32-hex challenge, fresh 32-hex nonce and
hex HMAC-SHA256 over the topic and first three fields joined with single spaces.
The bridge accepts a challenge for five seconds and consumes each nonce once.
The app verifies the HMAC over the result topic, action, nonce and receipt code
separated by spaces. No key travels over MQTT. The broker still controls access
to telemetry and native device traffic. Use a trusted network.

Other controllers under `garage/<id>` retain the original position-dependent
controls, pending action handling and fault checks.
