# H801 Projector — live acceptance (2026-11-25)

This document records the validation, deployment and live acceptance of the
Android `Bloodsucker` build that adds the native MQTT H801 projector. It is an
engineering record only. It does not claim any physically observed projector
output; every result below comes from MQTT telemetry, Android UI screenshots and
ADB state, which are explicitly labelled as such.

No broker, firmware, LedFx or unrelated device configuration was changed. No
credentials are recorded in this document or in the evidence directory.

## Environment

| Item | Value |
| --- | --- |
| Host working tree | `/home/void/bloodsucker` |
| Device | Pixel 6 (`oriole`), serial `1C181FDF60009P`, Android 16 / API 36 |
| Broker | `tcp://192.168.88.14:1883` (anonymous, no credentials) |
| H801 firmware | ESPHome `2026.11.1`, project `local.h801_projector` `1.0.3-ota` |
| App | `com.bloodsucker.home` versionName `0.1.13`, versionCode `14` |
| Artifact | `app/build/outputs/apk/debug/app-debug.apk` |

## Backups before changes

Evidence directory: `/home/void/bloodsucker-acceptance-backup`

- `retained_dump_raw.txt` — retained MQTT snapshot captured before any command
  (`mosquitto_sub -t '#'`, 1169 messages / ~1.6 MB, 15 s window, timeout exit).
- `installed-apk/bloodsucker-0.1.13-installed.apk` — first installed APK,
  SHA-256 `dbd4d7fafdae341ffae58a0270cbb30360ce15e72dac1d04d685bdbd095627ce`.
- `installed-apk/bloodsucker-0.1.13-h801-colorfix.apk` — APK after the colour
  picker fix, SHA-256
  `8fad832f66fee979512c7df540ecb1381b3ee0f2692db92d21ebbd0b5e08499d`.
- `prefs_before_fix.xml` — app preferences before the update. The app had never
  been installed on this device before this session (`firstInstallTime` and the
  first `lastUpdateTime` were both `2026-11-25 13:12:23`), so there was no
  pre-existing app data to preserve; the only preference was an installation
  client id.
- `live_state.log`, `live_commands.log`, `live_all_10s.txt` — live telemetry,
  command-topic and 10-second all-topic captures.
- `screen_*.png` — UI screenshots named at the point they were captured.

The installed APK is signed with the Android debug certificate
(`CN=Android Debug`, certificate SHA-256
`022cf998401a5129bbc780bf11e720c05751642f9c8506956e2bf32ddef2f1c5`,
APK Signature Scheme v2). It was installed with `adb install -r`; the app had no
previous signature to conflict with, and the later update preserved
`firstInstallTime=2026-11-25 13:12:23` and the existing client-id preference.

## Build and tests

Command (run in `/home/void/bloodsucker`):

```sh
./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug
```

Result after the fix below: **BUILD SUCCESSFUL**, 43 tasks, 7 executed;
`app/build/test-results/testDebugUnitTest/*.xml` reports **85 tests, 0 failures,
0 errors, 0 skipped** across 10 test classes. The debug APK was produced at
`app/build/outputs/apk/debug/app-debug.apk` (17,413,387 bytes).

## Bug found and fixed during acceptance

The first installed build crashed when the new H801 colour wheel was dragged:

```
FATAL EXCEPTION: main
Process: com.bloodsucker.home
java.lang.IllegalArgumentException: HSV (195.61644, 54.962532, 60.49017)
must be in range (0..360, 0..1, 0..1)
  at androidx.compose.ui.graphics.Color$Companion.hsv(Color.kt:662)
  at com.bloodsucker.home.MainActivityKt.ProjectorColorPicker(MainActivity.kt:521)
```

Root cause: `KasaColorWheel` reports saturation/brightness in `0..100`, but
`ProjectorColorPicker` kept them as `0..1` HSV components and passed them
directly to `Color.hsv` / `android.graphics.Color.HSVToColor`. The Kasa panel
was already using percent values correctly.

Fix (minimal, in `MainActivity.kt`): keep the picker state in percent and convert
to `0..1` only when constructing the preview colour and RGB triple. The value is
also clamped defensively. The preview marker now starts in the correct place
instead of the bottom-left corner.

After rebuild and `adb install -r`, the same drag + `Apply colour` produced:

```
13:29:47 projector-h801/light/projector_rgb/command {"state":"ON","color":{"r":15,"g":191,"b":253}}
13:29:48 projector-h801/light/projector_rgb/state {"color_mode":"rgb","state":"ON","brightness":59,"color":{"r":15,"g":191,"b":253}}
```

The app process stayed alive and the reported brightness was preserved.

## MQTT contract observed live

Topics and payloads matched the documented H801 contract:

| Purpose | Topic | Observed payloads |
| --- | --- | --- |
| RGB state | `projector-h801/light/projector_rgb/state` | JSON `state`, `brightness`, `color` |
| White state | `projector-h801/light/projector_white/state` | JSON `state`, `brightness` |
| Motor state | `projector-h801/fan/projector_motor/state` | plain `ON` / `OFF` |
| Speed state | `projector-h801/fan/projector_motor/speed_level/state` | `1..100` |
| Mode state | `projector-h801/select/control_mode/state` | `Manual` / `Streaming` |
| Availability | `projector-h801/status` | `online` |
| Commands | `.../command` topics | minimal JSON / documented text, not retained |

The retained snapshot did not contain the projector light/fan/select states at
first dump time; an exact-topic subscription then returned the retained
`projector-h801/status online` and the current state topics. The firmware's
`esphome/discover/projector-h801` retained payload reports project version
`1.0.3-ota`.

## Manual / Streaming gating (UI + MQTT)

- With mode `Streaming`, the projector panel showed
  `Owner: LedFx / E1.31 stream` and
  `RGB, white and motor controls are disabled while Streaming.` The RGB, white
  and motor On/Off buttons, brightness sliders and `Apply colour` were greyed
  out (`screen_projector_expanded3.png`, `screen_fixed_streaming.png`).
- A tap on the disabled RGB `On` button produced **no** command on any
  `projector-h801/.../command` topic (command log remained empty for that
  event).
- The `All off (Motor + lights)` button remained enabled while Streaming.
- Switching to `Manual` from the UI published
  `projector-h801/select/control_mode/command Manual`; the firmware reported
  `select/control_mode/state Manual` and `fan/projector_motor/state OFF`. The UI
  then enabled the RGB/white/motor controls (`screen_manual_ready.png`).
- Switching back to `Streaming` published the mode command and the firmware
  resumed E1.31. The `e131_accepted_packets` counter increased
  (`121729` → `122553` in the first 15 s) and the UI returned to the disabled
  Streaming state.

## Eight output combinations (Manual)

Bit order below is `[RGB, white, motor]`. All transitions were made with the app
UI buttons; each resulting state was read from the firmware's own state topics.

| State | Action and command timestamp | Reported telemetry |
| --- | --- | --- |
| `100` | initial Manual state after mode switch at 13:20:05 | RGB ON 178 `#B6ECFF`; white OFF; motor OFF |
| `000` | RGB Off, 13:20:44 | RGB OFF brightness 178; white OFF; motor OFF |
| `001` | White On, 13:21:09 | white ON 255; RGB OFF; motor OFF |
| `011` | Motor On, 13:21:17 | motor ON 55; white ON 255; RGB OFF |
| `010` | White Off, 13:21:25 | white OFF 255; RGB OFF; motor ON 55 |
| `110` | RGB On, 13:21:51 | RGB ON 178; white OFF; motor ON 55 |
| `111` | White On, 13:22:17 | RGB ON 178; white ON 255; motor ON 55 |
| `101` | Motor Off, 13:22:24 | RGB ON; white ON; motor OFF 55 |
| `100` | White Off, 13:22:40 | RGB ON; white OFF; motor OFF 55 |

Independent settings, each reported by the firmware without changing the other
channels:

| Setting | Command | Reported result |
| --- | --- | --- |
| White brightness | `{"state":"ON","brightness":122}` at 13:22:57 (UI slider) | white ON 122; RGB unchanged |
| Motor speed | `68` at 13:23:06 (UI slider) | speed 68; motor power stayed OFF |
| RGB brightness | `{"state":"ON","brightness":59}` at 13:23:29 (UI slider) | RGB ON 59; colour preserved |
| RGB colour | `{"state":"ON","color":{"r":15,"g":191,"b":253}}` at 13:29:47 (UI wheel + Apply) | colour `(15,191,253)`; brightness 59 preserved |

## All off while streaming — FAILED under real broker load

This acceptance case did **not** complete as specified.

1. At 13:30:12 the projector was Streaming. The app showed the Streaming panel
   and the E1.31 counter was increasing.
2. `All off` was pressed at 13:31:10. The app published only the first step:

   ```
   13:31:10 projector-h801/select/control_mode/command Manual
   ```

3. The firmware confirmed the mode and stopped the stream:

   ```
   13:31:11 projector-h801/select/control_mode/state Manual
   13:31:11 projector-h801/fan/projector_motor/state OFF
   ```

4. No `fan/projector_motor/command OFF`, no RGB `{"state":"OFF","transition":0}`
   and no white `{"state":"OFF","transition":0}` were published in the following
   ten seconds (or later). The all-off flow aborted because its 5 s Manual
   barrier did not observe the confirmation in time. This is the documented
   safe-abort branch: it did not send OFF commands without confirmation.
5. The app UI remained on the stale Streaming/motor-on view for several minutes
   after the firmware had reported Manual, confirming that the app had not yet
   processed the confirmation.
6. A second attempt at 13:39:50 produced no command at all; this attempt is not
   counted as evidence because the tap may have missed the scrolled button.

Cause observed on the real broker: the app subscribes to `#`, and the broker
continuously publishes BLE traffic at roughly 100 messages/s (1032 messages in
a 10-second all-topic capture, dominated by `ble/blacklight/...`). The app's
diagnostics advanced from 802 to 1487 recognized and 8675 to 17886 ignored
messages over several minutes, i.e. it was processing at roughly 28 messages/s
and falling behind. Projector mode/state reports therefore arrived at the
projector state machine far later than 5 seconds. The H801 command safety rules
worked as designed (no OFF without a fresh Manual report), but the user-visible
all-off-while-streaming behaviour failed in this environment.

### Final safe restore (direct MQTT, not app all-off)

Because the app all-off flow failed, the projector was restored with the exact
same documented command payloads through a bounded broker publish sequence:

```
13:40:56 projector-h801/select/control_mode/command Manual
13:40:59 projector-h801/fan/projector_motor/command OFF
13:41:00 projector-h801/light/projector_rgb/command {"state":"OFF","transition":0}
13:41:01 projector-h801/light/projector_white/command {"state":"OFF","transition":0}
```

Firmware telemetry confirmed the final state:

```
13:40:56 select/control_mode/state Manual
13:40:59 fan/projector_motor/state OFF
13:41:00 light/projector_rgb/state {"state":"OFF","brightness":0,"color":{"r":15,"g":191,"b":253}}
13:41:02 light/projector_white/state {"state":"OFF","brightness":0}
```

The E1.31 accepted-packet counter stopped incrementing after the Manual switch
(last value `133661`) and no LedFx universe was reconfigured.

Shortly after the final snapshot, `projector-h801/status` began alternating
`online` and `offline` within seconds, while `sensor/uptime` continued to
increase (`5155` -> `5255` s), so this was not a device reboot. ICMP to
`192.168.88.46` returned 100% loss. The retained state still reported Manual and
all outputs off. No physical power cycle was performed, and the firmware was not
modified. A later check returned `status online` again with the same retained
Manual/all-off state; ICMP remained blocked.

## Reconnect and restart

- **App restart:** the app was force-stopped and relaunched. It reconnected,
  rebuilt state from retained topics and showed the previously reported Manual
  state, RGB ON 59, colour `#B6ECFF` (`screen_after_fix_launch.png`,
  `screen_fixed_proj1.png`). No app data was lost across `adb install -r`.
- **MQTT reconnect:** phone Wi-Fi was disabled for ~20 s (the broker was not
  touched). The app showed `Connecting…`, the reconnect icon and disabled
  projector controls (`screen_wifi_off.png`). Wi-Fi was re-enabled; the app
  reconnected after its bounded backoff (about 60 s total) and showed
  `Connected to 192.168.88.14:1883` with the retained Streaming state restored
  and RGB/white/motor still gated (`screen_wifi_on2.png`).
- **Device reboot:** not attempted. The device is credential-protected and a
  reboot could leave it at a lock screen with no available way to continue the
  session, so this was deliberately out of scope.

## Deployment and Git

The APK was installed on the device with `adb install -r` and the app data was
preserved (verified by the unchanged `firstInstallTime` and client-id
preference).

The working tree had no `.git` directory. A repository was initialised from the
existing remote `main` (`bfa566a`, the published v0.1.11 tree), the local changes
were committed on top of it, and the commit was pushed without force:

```
7457d70 Add H801 projector support and fix colour picker units
bfa566a Bump Bloodsucker to v0.1.11 and trigger APK release
```

- Remote: `git@github.com:voidnullvalue/bloodsucker.git` (GitHub redirects this
to the canonical `voidnullvalue/Bloodsucker` repository).
- Push: `bfa566a..7457d70  main -> main`, verified with `git ls-remote origin
  refs/heads/main` returning `7457d70f6ea7c9e7003bd65618a940d1f5bc8376`.
- No force push, no rewrite of published history, and no fabricated commits.
- SSH authentication to GitHub was available and used (`git@github.com`); no
  credentials were printed or stored.

The repository's existing `.github/workflows/android.yml` runs on `main` and
will publish a release APK for this commit. The workflow run itself was not
observed because the `gh` CLI is not installed on the host; the push and remote
head were verified directly.

## Limitations

- No physical observation of light, motor or projector output was made. Every
  claim is based on reported MQTT telemetry and UI state.
- All-off while Streaming failed under the real BLE flood and is not accepted
  as passing. The safe-abort behaviour itself was correct.
- The same flood makes projector state updates in the UI lag by seconds to
  minutes; this is an app-wide MQTT throughput limitation, not specific to the
  H801 command encoding.
- `uiautomator dump` returned `null root node` for this app on this ROM, so UI
  verification used screenshots and coordinate taps rather than a full
  accessibility hierarchy.
- No firmware, LedFx/E1.31 universe, broker, or unrelated device configuration
  was changed. No credentials were read or stored.

## Corrective update — all-off while Streaming now passes (2026-11-25 evening)

The failure recorded above ("All off while streaming — FAILED under real broker
load") is fixed. The earlier broad, uncommitted BLE/parser/diagnostic
optimizations (a `ble/` byte pre-filter in `TopicDiscovery`, coalesced ignored
topic counters, and swallow-all handler exceptions in `MqttClient`) were
**reverted**. Wildcard `#` discovery/BLE ingest is byte-for-byte the previously
accepted code. The fix is instead a dedicated single-purpose connection for the
H801 projector.

### What changed

- `app/src/main/java/com/bloodsucker/home/mqtt/MqttClient.kt` — added a
  `subscriptions` parameter (default is the existing discovery policy:
  native exact topics then `#`). A connection can now request only the exact
  topics it owns.
- `app/src/main/java/com/bloodsucker/home/data/HomeRepository.kt` — the H801
  projector now has its own exact-topic MQTT client
  (`ProjectorH801.prioritySubscriptions` only) on a separate socket with its own
  client id. All H801 state is applied from that connection and all H801
  commands are published on it. H801 topics arriving on the wildcard `#`
  connection are ignored as stale duplicates. Projector availability/mode are
  tracked against a dedicated projector-connection epoch and the all-off barrier
  waits on a projector-only signal, so it no longer depends on wildcard
  throughput. Reconnect drops queued commands and invalidates stale
  availability/mode (no replay, no stale-authorization bypass).
- `app/src/test/java/com/bloodsucker/home/data/ProjectorControlIsolationTest.kt`
  — focused isolation/flood regression (5 tests): wildcard duplicates ignored;
  wildcard discovery unchanged; all-off Manual barrier completes while the
  wildcard is flooded and every command is published on the exact-topic client
  only; projector reconnect invalidates epochs; disconnect drops a queued slider
  and never replays it. The prior uncommitted broad flood tests were removed.
- `app/src/main/java/com/bloodsucker/home/discovery/TopicDiscovery.kt` —
  restored to HEAD (unchanged).

No firmware, LedFx, E1.31 universe, AutoLED, or unrelated UI change was made.

### Build and tests

```sh
./gradlew --no-daemon --console=plain testDebugUnitTest assembleDebug
```

**BUILD SUCCESSFUL**. `app/build/test-results/testDebugUnitTest/*.xml` reports
**90 tests, 0 failures, 0 errors, 0 skipped** across 11 test classes (including
the new `ProjectorControlIsolationTest`, 5 tests). Debug APK:
`app/build/outputs/apk/debug/app-debug.apk`, 17,413,387 bytes, SHA-256
`c07da3bbc7d8b2152071f64e85fdd60f538b28db204368acaa0243de9055c4dd`.

### Deployment

- Installed-APK backup before update:
  `/home/void/bloodsucker-acceptance-backup/installed-apk/bloodsucker-0.1.13-pre-isolation-installed.apk`
  SHA-256 `8fad832f66fee979512c7df540ecb1381b3ee0f2692db92d21ebbd0b5e08499d`.
- `adb -s 1C181FDF60009P install -r app/build/outputs/apk/debug/app-debug.apk`
  → `Success`. `lastUpdateTime=2026-11-25 14:25:16`, `firstInstallTime`
  preserved at `2026-11-25 13:12:23`, existing broker/client-id preferences
  preserved.

### All-off while Streaming — PASSED under real broker + BLE load

Evidence: `/home/void/bloodsucker-acceptance-backup/corrective/alloff_capture.log`,
`screens *_streaming.png`, `screen_alloff_find4.png`, `screen_after_alloff.png`.

The projector was Streaming with a live E1.31 sender (the accepted-packet
counter was increasing). The wildcard `#` connection was simultaneously flooded
by the BLE bridge (the app showed live BLE/Govee devices and `Just now` updates).
At 14:31:18 the app's `All off (Motor + lights)` button was pressed:

```
2026-11-25T14:31:17-0600 projector-h801/fan/projector_motor/state ON
2026-11-25T14:31:17-0600 projector-h801/select/control_mode/state Streaming
2026-11-25T14:31:17-0600 projector-h801/sensor/e131_accepted_packets/state 138015
2026-11-25T14:31:17-0600 projector-h801/sensor/e131_accepted_packets/state 138374
2026-11-25T14:31:18-0600 projector-h801/select/control_mode/command Manual
2026-11-25T14:31:18-0600 projector-h801/select/control_mode/state Manual
2026-11-25T14:31:18-0600 projector-h801/fan/projector_motor/command OFF
2026-11-25T14:31:18-0600 projector-h801/light/projector_rgb/command {"state":"OFF","transition":0}
2026-11-25T14:31:18-0600 projector-h801/light/projector_white/command {"state":"OFF","transition":0}
2026-11-25T14:31:18-0600 projector-h801/fan/projector_motor/state OFF
2026-11-25T14:31:19-0600 projector-h801/light/projector_rgb/state {"color_mode":"rgb","state":"OFF","brightness":0,"color":{"r":15,"g":191,"b":253}}
2026-11-25T14:31:19-0600 projector-h801/light/projector_white/state {"color_mode":"brightness","state":"OFF","brightness":0,"color":{}}
```

- The app published `select/control_mode/command Manual` and the firmware
  reported `select/control_mode/state Manual` **before** any output OFF command
  was published. The motor `OFF`, RGB `{"state":"OFF","transition":0}` and white
  `{"state":"OFF","transition":0}` commands were then published in the same
  second — far inside the existing 5 s barrier (previously this never happened
  at all under the flood).
- Reported-only semantics preserved: the OFF payloads use `transition:0`; the
  firmware confirmed motor `OFF`, RGB `OFF` brightness 0, white `OFF`
  brightness 0, mode `Manual`, `status online`.
- **No stream override:** in Streaming the accepted-packet counter was
  increasing (138015 → 138374). After the Manual switch it froze at **138474**
  and was static across three samples over roughly 6 s, and still `138474` at
  14:33:07 in the reconnect capture. The E1.31 sender could no longer drive the
  output; the Manual/all-off state held. No universe was reconfigured.

### Reconnect — no stale replay

Evidence: `/home/void/bloodsucker-acceptance-backup/corrective/reconnect_capture.log`,
`screen_after_reconnect.png`.

Phone Wi-Fi was disabled for ~12 s (`svc wifi disable` at 14:32:06, re-enabled
14:32:18) while a `projector-h801/#` capture ran, then the app was left ~45 s to
reconnect. The capture contained **no `projector-h801/.../command` message** — no
queued or stale command was replayed on reconnection. The app reconnected
(`Connected to 192.168.88.14:1883`), rebuilt projector state from retained
topics (Online • reported, mode `Manual`, motor/RGB/white off) and kept the
controls correctly gated. The in-process reconnect-epoch / queued-command-drop
path is also covered deterministically by `ProjectorControlIsolationTest`.

### Limitations of this corrective run

- No physical observation of light, motor or projector output was made; all
  claims are MQTT telemetry, Android screenshots and ADB state.
- The E1.31 sender identity was not inspected; only the firmware's own
  accepted-packet counter was used to show the stream was active and then
  stopped. No E1.31/LedFx configuration was read or changed.
- UI interaction used coordinate taps on the Pixel 6 (1080x2400); the RGB colour
  wheel is stateful, so one exploratory scroll changed the (disabled, unapplied)
  colour-picker preview only — no colour command was published (`Apply colour`
  stayed disabled in Streaming).
- `uiautomator dump` still returns `null root node` on this ROM.
