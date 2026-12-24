# Startup reliability, steering-wheel input, theme sync and cluster/HUD analysis

Scope: the seven issues raised for GMC Sierra 2025 — adapter-not-responding at startup, the
recurring USB permission prompt, CarPlay light/dark instability, the Siri button, the
end-call button, a full steering-wheel audit, and missing HUD turn indicators.

> [!IMPORTANT]
> **Nothing in this document was validated on a vehicle.** It was produced by reading the
> tree. The authoring environment had no Android SDK, no `adb`, no `gradlew.bat` and a JDK
> (26) newer than any AGP supports, so the project was never compiled and no change here has
> been run. Every "Validation" section below states what still needs to be observed on the
> truck. Treat the fixes as reviewed-but-unverified.

> [!NOTE]
> Several in-code references to `documents/reference/gminfo/...` are now dangling —
> `documents/reference/gminfo/README.md` says that material moved to an external
> `gminfo_resources` repo. Claims sourced from those paths could not be re-verified here and
> are labelled accordingly.

> [!WARNING]
> **Partly superseded (2026-09-22)** by
> [`diagnostics_usb_voice_call_theme_report.md`](diagnostics_usb_voice_call_theme_report.md),
> which re-derived these issues from the tree and AOSP source:
> - **§3 (USB prompt)** missed that AOSP sends `ACTION_USB_DEVICE_ATTACHED` to running apps
>   *before* it grants permission, and that AOSP car products route attaches to CarUsbHandler,
>   which never reads the "Always open" association. See report §10.
> - **§1.7 and §4 (theme)** describe an implementation that sent its only unconditional write
>   before any phone session existed and listened only while `MainActivity` was visible; the field
>   report after it was "night/light mode won't change". §4's claim that reading the vehicle
>   property needs privileges is wrong. See report §25.

---

## 1. Architecture as it actually exists

The app is an AAOS host application that projects CarPlay / Android Auto from a Carlinkit
CPC200 USB dongle (the "Auto Box"). It is **not** privileged and is **not** installed to
`/system/priv-app/`.

```
iPhone / Android phone
  │  (wireless or USB, adapter-internal)
CPC200-CCPA dongle  ── USB bulk ──▶  UsbDeviceWrapper       (transport, read loop)
                                       │
                                     AdapterDriver          (framing, heartbeat, init seq)
                                       │
                                     CarlinkManager         (session state machine)
                                       ├──▶ H264Renderer        video
                                       ├──▶ DualStreamAudioManager / MicrophoneCaptureManager
                                       ├──▶ MediaSessionManager → AAOS Media Center / cluster card
                                       └──▶ NavigationStateManager → CarlinkClusterService (Car App Library)
                                                                        │
                                                          Templates Host → cluster / HUD
```

Key consequence for issues 4–7: **the only channels this app has to the vehicle are
MediaSession, the Car App Library cluster session, and the USB command protocol.** It has no
vehicle-signal access at all — there is no use of `CarPropertyManager`, `VehiclePropertyIds`,
`CarSensorManager` or any `android.car` API anywhere in `app/src`.

### 1.1 Startup flow

1. `MainActivity.onCreate` — logging, cluster component state, display mode; defers
   `initializeCarlinkManager()` to `window.decorView.post {}` so insets are readable.
2. `CarlinkManager.start()` (suspend, on `Dispatchers.IO`):
   - `stop()` if a driver already exists → `State.CONNECTING`
   - audio init
   - `findDevice()` — polls the USB bus
   - `openWithPermission()` — `hasPermission()` then `requestPermission()` if needed
   - writes `DisconnectPhone` + `CloseDongle` to clear stale adapter session, then settles
   - builds `AdapterDriver`, runs the init sequence, starts heartbeat (2 s) and read loop
   - arms the pair timeout (15 s → `WIFI_PAIR`)
3. Adapter replies `PLUGGED` → phone type known → codec started → `STREAMING`.

There is **no** `BOOT_COMPLETED` receiver and no manifest `<receiver>` of any kind. The app
starts when the user launches it or when the system routes a `USB_DEVICE_ATTACHED` intent to
`MainActivity`'s intent-filter.

### 1.2 USB detection flow

`UsbDeviceWrapper.findDevices()` filters `usbManager.deviceList` through
`KnownDevices.isKnownDevice(vid, pid)`. `KnownDevices.DEVICES` and
`res/xml/usb_device_filter.xml` were cross-checked and **agree exactly** — three pairs:
`0x1314/0x1520`, `0x1314/0x1521`, `0x08E4/0x01C0`. A filter/matcher mismatch was ruled out as
a cause of issue 2.

### 1.3 Adapter handshake flow

`AdapterDriver.start()` writes the init sequence from
`MessageSerializer.generateInitSequence()`; the read loop enforces two timeouts — a 15 s
initial-response deadline (`INITIAL_RESPONSE_TIMEOUT_MS`) and a mid-session silence detector
(2 × read timeout). Both surface through `UsbDeviceWrapper.Callback.onError` →
`AdapterDriver`'s `errorHandler` → `CarlinkManager.handleError`.

### 1.4 Steering-wheel input flow

**Before this change set there was none.** A repository-wide search for `onKeyDown`, `onKeyUp`,
`dispatchKeyEvent`, `KeyEvent`, `onMediaButtonEvent`, `MEDIA_BUTTON`, `MediaButtonReceiver`,
`registerMediaButtonEventReceiver` and `CarInputManager` returned **zero matches across all
157 files**. The only working steering-wheel functions were media transport, and they arrive
indirectly:

```
GM AAOS translates the key → MediaController transport command
  → UsbAdapterPlayer.handleSetPlayWhenReady / handleSeek / handleStop
  → MediaSessionManager.playerCallback
  → CarlinkManager.sendKey(CommandMapping)
```

That path forwards exactly four commands: `PLAY(201)`, `PAUSE(202)`, `NEXT(204)`, `PREV(205)`
(`onStop` also maps to `PAUSE`). `PLAY_PAUSE(203)` and `HOME(200)` were defined and never sent.

### 1.5 Vehicle signal flow

Does not exist. See §1. Nothing subscribes to CAN, vehicle properties, or sensors.

### 1.6 Cluster / HUD rendering flow

```
adapter → NavigationStateManager ─┬─▶ Maneuver.TYPE_* enum      (ManeuverMapper)
                                  ├─▶ per-maneuver Bitmap       (ComposedIconStore / IconBitmapRenderer)
                                  └─▶ AA bitmap shim            (ClusterIconShimProvider)
                                        │
                              CarlinkClusterService (Car App Library) → Templates Host → cluster/HUD
```

On the GM VCU platform (Bosch VCUNH1, AAOS 14) the cluster is a separate QNX safety-domain VM
that renders a native Altia sprite selected from the `Maneuver.TYPE_*` enum and **masks the
app-supplied bitmap/URI entirely**. `PlatformDetector.isVcuCluster()` detects this
(best-effort, self-described as untested) and `CarlinkManager.init` disables bitmap compose
when it fires. Only the enum reaches the cluster there.

### 1.7 Theme synchronisation flow

**Before this change set there was none.** `CommandMapping.ENABLE_NIGHT_MODE(16)` /
`DISABLE_NIGHT_MODE(17)` and `FileAddress.NIGHT_MODE("/tmp/night_mode")` were defined and
never referenced outside their declarations. No `onConfigurationChanged` override existed
anywhere. `ui/theme/Theme.kt` follows `isSystemInDarkTheme()` but themes only the app's own
Compose UI (settings/main screen) — the projected H.264 stream is unaffected by it.

**Current flow (2026-09-22):** the process-wide configuration reaches
`CarlinkManager.onHostConfigurationChanged` through an application-context `ComponentCallbacks`
(and `MainActivity.onConfigurationChanged` while visible); `platform/NightModeSync` decides when
`StartNightMode`/`StopNightMode` is written — primer when the adapter is ready, unconditional
re-send on the phone session's first video frame, then real transitions only. Every decision is
journaled on `CL.THEME`. Details: report §25.

---

## 2. Issue 1 — "Adapter not responding — unplug and replug adapter"

### Root cause

That exact string is only reachable from the exhausted-backoff branch of
`scheduleReconnect()`, i.e. after `MAX_RECONNECT_ATTEMPTS` (5) failures, and only when none
of the escalation patterns matched. Three independent defects feed it.

**1a — the teardown settle window was below the measured hardware envelope.** `start()` wrote
`DisconnectPhone` + `CloseDongle` and then slept **200 ms**. The comment immediately below
that sleep recorded measured `CMD_STOP_PHONE_CONNECTION` use-times of **277–287 ms on GM
AAOS** and said in as many words: *"200ms sleep is BELOW the envelope; raise to 300ms if races
recur."* So the init sequence could begin while the adapter was still processing teardown,
the `Open()` was dropped, and the failure surfaced ~15 s later as the initial-response
timeout. This is the highest-probability cold-boot cause, because ignition-on is exactly when
the adapter is slowest.

**1b — recoverability was decided by substring-matching human-readable error text.**

```kotlin
private fun isUsbDisconnectError(error: String): Boolean {
    val lowerError = error.lowercase()
    return lowerError.contains("disconnect") || lowerError.contains("detach") ||
        lowerError.contains("transfer") || lowerError.contains("usb")
}
```

`scheduleReconnect()` ran only if that returned true. One of the three `onError` producers is
a generic catch forwarding `e.message ?: "Unknown error"` (`UsbDeviceWrapper.kt:677`), so any
exception whose message missed all four substrings — an `IllegalStateException`, or a message
of literally `"null"` — scheduled **no reconnect at all** and parked the app in
`DISCONNECTED` with no recovery path and whatever stale status text was last set.

**1c — `findDevice()` returning null was a silent dead end.** `start()` set
`"Adapter not found"` and returned without scheduling anything. The poll budget was
10 attempts × 3 s = 30 s, measured from app start — which at ignition-on runs concurrently
with the dongle's own boot. If the adapter enumerated at second 31 it was never picked up.
The only other recovery was `MainActivity.onNewIntent(USB_DEVICE_ATTACHED)`, which requires
this app to already be the system's default handler for the device — **precisely the condition
that is not met while issue 2's prompt is still appearing.** Issues 1 and 2 compound.

**1d — escalation state survived power cycles.** `consecutiveNoResponse` and
`shortLivedStreamingCount` are deliberately not reset in `handleError` (documented as
intentional), and a give-up leaves no scheduled retry. If the process survived a sleep/wake
cycle, the truck could come back up already parked on the give-up message.

### Evidence

- `CarlinkManager.kt` — give-up branch and its four-way `when`.
- `CarlinkManager.kt` — the 200 ms sleep and the comment stating 277–287 ms.
- `CarlinkManager.kt` — `isUsbDisconnectError` and its single call site.
- `UsbDeviceWrapper.kt:451`, `:462`, `:677` — the only three `onError` producers.
- `MainActivity.kt` — `onNewIntent` auto-connect; no manifest `<receiver>` in the manifest.

### Implemented fix

- Settle window raised to a named `ADAPTER_TEARDOWN_SETTLE_MS = 350L` (worst observed
  287 ms + ~20 % headroom) and switched from `Thread.sleep` to `delay`, since `start()` is a
  suspend function and must not block a `Dispatchers.IO` thread for a third of a second.
- `isUsbDisconnectError` **deleted** and the gate removed. Every path into `handleError`
  originates in the read loop's `onError`, so all are transport failures and all are
  recoverable; `scheduleReconnect()` is now unconditional. Classifying by substring was the
  defect, so the gate is gone rather than extended with more substrings.
- `findDevice()` null now routes through `scheduleReconnect()` instead of returning, reusing
  the existing backoff and foreground-service handling rather than adding a second retry loop.
  Poll budget raised to `FIND_DEVICE_MAX_ATTEMPTS = 20` (60 s).
- New `CarlinkManager.onUsbDeviceAttached()` clears the previous power cycle's escalation
  counters and backoff and starts a connection. It no-ops unless `DISCONNECTED`, so an attach
  during a live session cannot tear it down.
- New runtime-registered `usbAttachReceiver` in `MainActivity`, alongside the existing detach
  receiver. This is the part that makes ignition-cycle recovery independent of default-handler
  status. Registered at runtime and **not** in the manifest on purpose — a manifest receiver
  would additionally launch the app on attach and race the launcher activity.

### Validation still required on the truck

- Cold boot and ~10 ignition off/on cycles: confirm connection without touching the screen.
- Confirm `[USB_SCAN]` shows the adapter found, and how many retries it took.
- Confirm the 350 ms settle removed the `"no initial response from adapter"` entries.
- Force the 1b path (unplug mid-stream) and confirm a reconnect is now always scheduled.

---

## 3. Issue 2 — "Allow Carlink to access Auto Box?" every startup

> [!WARNING]
> Superseded — see the banner at the top and report §10. The statement below that the app "is
> not prompting redundantly" did not hold for the code before 2026-09-22: its runtime attach
> receiver reacted to the attach broadcast, which AOSP sends before its own grant, and prompted
> over a grant that was already in flight.

### What was ruled out

A VID/PID mismatch between `usb_device_filter.xml` and `KnownDevices` — they agree exactly
(§1.2). This was the leading hypothesis and it is **wrong**.

### Root cause — partially outside this app

The manifest already declares the `USB_DEVICE_ATTACHED` intent-filter plus the
`usb_device_filter` meta-data on `MainActivity`. That is the *only* in-app mechanism that can
suppress the prompt: when the user ticks "Always open Carlink when Auto Box is connected",
Android records a default-handler association and thereafter launches the app on attach **with
implicit permission**, so no dialog appears. `openWithPermission()` already checks
`hasPermission()` before prompting, so the app is not prompting redundantly.

An `UsbManager.requestPermission()` grant is scoped to the attached device instance and is
revoked on detach by design, so a per-ignition-cycle re-grant is expected *unless* the
persistent association is working. The remaining candidates for why it is not are all off-app
and cannot be distinguished without vehicle logs:

1. **Descriptor drift.** Android keys the saved association on the device descriptor — vendor,
   product, class/subclass/protocol, manufacturer, product name, serial. A dongle that reports
   no serial, a changing serial, or re-enumerates under a different PID (a `0x1520` ↔ `0x1521`
   mode switch is exactly the shape of thing CPC200-class dongles do) will not match the saved
   record.
2. **Head unit not persisting `usb_device_manager.xml`** across power cycles.

> [!WARNING]
> If either holds, **this is not fixable from inside a non-privileged app.** The honest
> expected outcome is "diagnosable", not "eliminated". Do not treat the dialog as guaranteed
> to disappear.

### Implemented fix

No behavioural change was appropriate without evidence. What was added is the diagnostic that
distinguishes the two candidates: `logUsbBusSnapshot()` logs, on every `findDevice()` miss,
each attached device's VID, PID, class/subclass/protocol, manufacturer, product name, serial,
and whether `KnownDevices` matched. Compare the `[USB_SCAN]` line across ignition cycles:

- **PID or serial changes between cycles** → candidate 1 confirmed. Remedy is to widen
  `KnownDevices` + `usb_device_filter.xml` to cover every PID the dongle presents, which lets
  one association match all of them.
- **Descriptor identical every cycle and the prompt still returns** → candidate 2. Off-app;
  the only real remedies are a privileged/system install or an OEM-side change.

### Validation still required

Capture `[USB_SCAN]` across at least three ignition cycles and compare the descriptors.

---

## 4. Issue 3 — CarPlay light/dark instability

### Root cause

The app never told the adapter or the phone anything about day/night. `ENABLE_NIGHT_MODE(16)`
and `DISABLE_NIGHT_MODE(17)` existed in `CommandMapping` and were never sent; there was no
`onConfigurationChanged` override anywhere in the tree; nothing read a light sensor or a
vehicle day/night property.

> [!IMPORTANT]
> The reported *flicker* therefore cannot have originated in this repository — there was no
> code to flicker. Whatever is toggling CarPlay's appearance today is the phone's or the
> dongle's own behaviour. What is implemented below is the missing feature (so the projection
> follows the vehicle at all), plus the dedupe that prevents this app from *becoming* a new
> flicker source.

### Implemented fix (superseded 2026-09-22)

> [!WARNING]
> The first implementation (`setNightMode` / `sendInitialNightMode` / `resetNightModeState`,
> listening only in `MainActivity.onConfigurationChanged`) was followed by the field report
> "night/light mode won't change". Its one unconditional write ran right after the adapter init
> sequence, while the adapter was still waiting for a phone, and the dedupe then suppressed every
> later write of the same value; and a stopped activity receives no configuration callback, so a
> transition made while another app was in front was never sent. Those functions are gone.

Current design (report §25 has the evidence and the vehicle procedure):

- `platform/NightModeSync` owns the write policy and is unit-tested: primer when the adapter is
  ready; **unconditional re-send on the phone session's first video frame**; afterwards only real
  transitions; a failed write is not remembered; session end forgets everything but the host value.
  The dedupe is kept for the reason given originally — one transition can arrive through several
  callbacks, and every write re-themes the phone's UI.
- The host value comes from the process-wide configuration via an application-context
  `ComponentCallbacks`, which the platform dispatches to every non-cached process, with
  `MainActivity.onConfigurationChanged` as a second path. The value is never read from the
  activity's own resources, which are stale while it is stopped.
- Every decision is journaled on `CL.THEME` and shown under Diagnostics → Day/night.

`Configuration.uiMode` remains the source, but not for the reason previously given. The
vehicle's `NIGHT_MODE` property is guarded by `android.car.permission.CAR_EXTERIOR_ENVIRONMENT`,
whose protection level is `normal`, and a light sensor needs no permission at all — neither
requires privileges. `uiMode` is preferred because AOSP `CarNightService` applies the property to
`UiModeManager` only while the display is not forced to day or night, so the raw property would
disagree with a user-forced display mode. It is the documented fallback if the head unit is shown
never to publish day/night through `uiMode`.

### Validation still required

Report §25 and §22: toggle the vehicle's display day/night setting (or
`adb shell cmd uimode night yes|no`) with Carlink in front **and** behind another app; expect one
`host_night_mode` and one `night_mode … action=SENT` record per real transition on `CL.THEME`, and
one `PHONE_SESSION_STARTED SENT` record per phone session.

---

## 5. Issues 4, 5, 6 — Siri button, end-call button, steering-wheel audit

### Root cause

Not a bug: **the feature was never implemented.** Zero key-event handling existed (§1.4). The
protocol commands existed and were never sent. The README documents this as out of scope:

> Steering Wheel Voice/Call Control doesn't work. That is a system-level app featuer and this
> is not that. If you want Steering Wheel Voice Controls, then ignore #1 and set the in-app
> adapter audio routing to Bluetooth.

### Pre-change audit of every steering-wheel function

| Function | Before | Protocol command | After |
| --- | --- | --- | --- |
| Voice assistant / Siri | not sent | `SIRI(5)` + `SIRI_BUTTON_UP(6)` | mapped |
| End / reject call | not sent | `PHONE_HANG_UP(301)` | mapped |
| Accept call | not sent | `PHONE_ANSWER(300)` | mapped |
| Combined hook toggle | not sent | `PHONE_HOOK_SWITCH(314)` | mapped |
| Play / pause | worked (MediaSession) | `PLAY(201)` / `PAUSE(202)` | unchanged — MediaSession stays authoritative |
| Track forward / backward | worked (MediaSession) | `NEXT(204)` / `PREV(205)` | unchanged — MediaSession stays authoritative |
| Volume up/down | local AAOS only | **no command exists** | deliberately unmapped |
| Intra-track seek | explicit no-op | **no command exists** | unchanged |

Three deliberate exclusions:

- **Media transport was left alone on purpose.** It already works via MediaSession. Mapping
  the raw keycodes as well would create a second route to the same commands, and on a head
  unit that both dispatches the key to the foreground window *and* routes it to the media
  session every press would be forwarded twice — harmless for play/pause, but a visible
  double-skip for next/previous. Regressing a working path to "fix" it would be a poor trade.
  If a head unit turns up that dispatches media keys to the window but not to the session
  (symptom: wheel track-skip dead, and `KEYCODE_MEDIA_NEXT` visible in the unmapped-key log),
  add them then — on that evidence.
- **Volume** belongs to AAOS `CarAudioService`; the protocol has no volume command and
  intercepting would desynchronise the vehicle's volume UI.
- **Seek** is unchanged because the phone owns playback position and no command exists.

So the mapper owns exactly what previously had no route at all: voice assistant and call
control.

### Implemented fix

- New `com.carlink.input.SteeringWheelKeyMapper` — a single keycode → action table, following
  the existing object-mapper pattern (`ManeuverMapper`, `PlatformDetector`).
- Siri is press/release-accurate: `ACTION_DOWN` → `SIRI`, `ACTION_UP` → `SIRI_BUTTON_UP`.
  CarPlay treats Siri as hold-to-talk, so this makes a short tap behave as a normal Siri
  session and a long hold as push-to-talk **without the mapper timing the press itself**. This
  is deliberately different from the earlier plan artifact, which proposed firing both down
  and up back-to-back — that would have made a long press impossible.
- `CarlinkManager.pressVoiceAssistant()`, `releaseVoiceAssistant()`, `sendKeyCommand()`.
- `MainActivity.dispatchKeyEvent` rather than `onKeyDown`/`onKeyUp`, because the latter only
  run for keys nothing else in the window consumed and call/media keys are routinely claimed
  earlier. Auto-repeat (`repeatCount > 0`) is swallowed so a held key fires once.

> [!NOTE]
> **Superseded.** The three `CarlinkManager` methods named above no longer exist. The mapper
> now emits semantic actions and the policy (including "leave the vehicle's mute alone when
> there is no call") lives in `com.carlink.input.VehicleKeyRouter`, reached via
> `CarlinkManager.routeVehicleKey`. The warning below about delivery was correct and is the
> reason the assistant route in
> [usb_voice_call_integration.md](usb_voice_call_integration.md) was added — read that
> document for the current design.

> [!WARNING]
> **Mapping a key does not guarantee it is ever delivered.** On AAOS,
> `KEYCODE_VOICE_ASSISTANT` / `KEYCODE_ASSIST` are normally routed straight to the active
> `VoiceInteractionService`, and `KEYCODE_CALL` / `KEYCODE_ENDCALL` to Telecom, without
> reaching a foreground activity. Reliable interception is what
> `CarInputManager.requestInputEventCapture` is for, and that needs a signature/privileged
> permission this app does not hold. The earlier plan artifact flagged the same risk. These
> mappings will work on a head unit that dispatches the key to the foreground window and be
> silently inert on one that does not — and **no app-side change can alter that.**

This is why the unmapped-key debug log matters: it records every keycode that does reach the
window, which is the only way to tell a wrong mapping from a key that never arrives. If the
buttons still do nothing, that log will be empty for them, and the README's Bluetooth
audio-routing workaround remains the only option.

### Validation still required

1. With the app foreground, press each wheel button and capture `[KEY]` and
   `[KEY] Unmapped key` lines. **Do this first** — it determines whether anything else is
   worth trying.
2. If voice/call codes never appear, the feature is blocked by platform privilege; report the
   captured codes so the mapping can be corrected if a different code is arriving.

---

## 6. Issue 7 — HUD maneuver indicator

Clarified with the requester as the **navigation maneuver arrow**, not vehicle blinkers.
(Blinkers and hazards are safety-domain signals; this app has no vehicle-signal access at all
and could not render them — see §1.5.)

### Root cause

Two findings, and the first is a trap rather than a bug.

**7a — `ManeuverIconRenderer`'s KDoc contradicted its own table.** The doc claimed
"CPManeuverType (1-54)" and "indices are 1-based per iAP2 spec; index 0 is used as a fallback
for unknown types". The array is unambiguously **zero-based**: 54 entries, index 0 is the real
"no turn" glyph, index 53 is the last type, and every per-line comment counts 0…53. The wire
format agrees — `Iap2ManeuverData` documents field `0x0003` as "CPManeuverType integer (0-53)"
and `Iap2RouteParser` reads it as a plain `u8` with no bias.

That incorrect comment is what led a prior session's plan artifact to propose shifting every
branch in `mapManeuverType` by `+1` and reindexing `CP_DRAWABLES`. **That change would have
mis-rendered every maneuver.** The artifact itself flagged it as an unverified assumption. It
was not applied here, and the comment was corrected instead so the trap is not re-entered.

**7b — on the GM VCU platform the app's icon cannot reach the cluster at all.** The cluster is
a separate QNX safety-domain VM rendering a native Altia sprite from the `Maneuver.TYPE_*`
enum; `setManeuverType()` forces the GM glyph and the app bitmap/URI is masked. This is
documented in the README and encoded in `PlatformDetector.isVcuCluster()` +
`CarlinkManager.init`. A 2025 Sierra is plausibly this platform (Bosch VCUNH1, AAOS 14) rather
than the author's 2024 Silverado gminfo3.7 — but `isVcuCluster()` is self-described as
best-effort and untested, and the supporting firmware documents have moved out of the repo.

> [!IMPORTANT]
> If the Sierra is VCU, no change in this repository can put a custom maneuver icon on the
> cluster or HUD. The only lever that reaches it is the enum, which already feeds through
> `ManeuverMapper`. The README also notes the author has no HUD to test against.

### Implemented fix

- Corrected the `ManeuverIconRenderer` KDoc and the table comment, with an explicit note not
  to introduce an off-by-one.
- `drawableForManeuver` now logs an out-of-range `cpType` under `Logger.Tags.PROTO_UNKNOWN`
  (a tag that bypasses log filtering) instead of silently substituting the no-turn glyph —
  previously an unmapped type was visually indistinguishable from a legitimate "no turn". The
  code comment had already suggested this.

### Validation still required — do this first

Report `Build.DEVICE`, `Build.PRODUCT` and `Build.ID` from the Sierra. `PlatformDetector`
logs them as `[PLATFORM] Detected: …` on a debug build. `device=burmese`, a product containing
`burmese`, or an ID starting with `VCU` means the VCU platform and 7b applies — in which case
stop, because the icon path is masked. Otherwise capture `[NAVI] Mapped CPManeuverType=…` with
a known route and compare the mapped type against the maneuver actually being driven.

---

## 7. Files changed

| File | Change |
| --- | --- |
| `CarlinkManager.kt` | settle constant + `delay`; `findDevice()` poll/logging/retry; removed `isUsbDisconnectError`; `onUsbDeviceAttached()`; night-mode send/guard/reset; key-command API |
| `MainActivity.kt` | `usbAttachReceiver`; `dispatchKeyEvent`; `onConfigurationChanged`; receiver registration/unregistration |
| `input/SteeringWheelKeyMapper.kt` | new — keycode → protocol mapping |
| `navigation/ManeuverIconRenderer.kt` | corrected indexing KDoc; out-of-range logging |

## 8. Summary against the original success criteria

| Criterion | Status |
| --- | --- |
| Adapter-not-responding eliminated | Three root causes fixed; **unverified on vehicle** |
| Permission dialog no longer appears | **Not achieved.** Diagnostics added; cause is likely off-app |
| CarPlay theme switching stable | Feature implemented with dedupe; original flicker source is not in this repo |
| Siri launches from wheel | Mapped; **delivery depends on head-unit privilege, may be inert** |
| End-call button works | Mapped; same caveat |
| All wheel controls function | Audited and mapped; volume/seek intentionally excluded |
| HUD turn indicators display | **Blocked if the truck is VCU.** Off-by-one trap documented and avoided |
| GMC Sierra 2025 testing passes | **Not done — no vehicle or SDK in the authoring environment** |
| Documentation | This file |
