# USB authorization, steering-wheel voice, and CarPlay call control

Investigation and implementation notes for three reported problems:

1. The "Allow Carlink to access Auto Box?" prompt returns after every restart, even with
   "Always open Carlink when Auto Box is connected" ticked.
2. The steering-wheel voice button shows *"Connect a Phone to Use its Feature"* instead of
   opening Siri.
3. The steering-wheel hang-up button mutes instead of ending a CarPlay call.

Plus the underlying question: does the CCPA-connected iPhone have to be registered as a
native Android/Bluetooth phone for any of this to work? (Short answer: no.)

> [!WARNING]
> **Superseded (2026-09-22)** by
> [`diagnostics_usb_voice_call_theme_report.md`](diagnostics_usb_voice_call_theme_report.md),
> which re-checked these notes against AOSP 12.1 and 14 source. Corrections to this document:
> - **Cause (a) below is half right.** On Android 12 (gminfo3.7) SystemUI's
>   `UsbPermissionActivity` does save the tick from `onDestroy()`, and only after an Allow tap
>   (Android 13+ moved this to `onConfirm()`). It is **not** destroyed by a focus change: it has
>   no pause or stop handling, so a Carlink window over it leaves it on screen but unanswerable,
>   and a close-system-dialogs event (`finishOnCloseSystemDialogs`) then finishes it with nothing
>   saved. The deferral and one-dialog-at-a-time fixes stand; the stated mechanism does not.
> - **Two causes were missing.** AOSP sends `ACTION_USB_DEVICE_ATTACHED` to running apps before
>   it grants permission, on both routing paths, and the runtime attach receiver added by this
>   change set prompted immediately, over a grant already in flight. And AOSP car products set
>   `config_UsbDeviceConnectionHandling_component` to CarUsbHandler, which keeps its own table and
>   never reads the association the tick writes — a concrete instance of cause (c) below. The
>   report (§10) and the `UsbAuthorization` KDoc re-letter the causes (a)–(e).

---

## 1. Architecture, as it actually is

The connection is `iPhone → CPC200-CCPA (Auto Box) → USB → head unit → Carlink`. The app is
a **USB host-mode client speaking the Carlinkit binary protocol**, not an Android Auto media
app and not an Android projection receiver. Nothing about the CarPlay session is visible to
the Android framework — no `Telecom` call, no Bluetooth HFP, no `CarProjectionManager`
registration.

Startup path:

```
MainActivity.onCreate
  ├─ initializeLogging / display mode / cluster component state
  ├─ window.decorView.post { initializeCarlinkManager() }   ← needs attached decorView for insets
  ├─ registerUsbDetachReceiver()   ← now registers ATTACH as well
  └─ (cluster enabled) launchCarAppActivity() after the first connect settles

MainScreen (Compose) LaunchedEffect
  └─ carlinkManager.initialize() → carlinkManager.start()

CarlinkManager.start()
  ├─ findDevice()              → UsbDeviceWrapper.findDevices(usbManager) filtered by KnownDevices
  ├─ UsbAuthorization.recordIdentity(...)   ← descriptor drift diagnostic
  ├─ usbDevice.openWithPermission()   → requestPermission() → system dialog → open() → claimBulkInterface()
  ├─ AdapterDriver.start()     → handshake, BoxSettings, heartbeat, read loop
  └─ messages → handleMessage(...) → video / audio / media / navigation / call state
```

Message handling all funnels through `CarlinkManager.handleMessage`, fed by
`UsbDeviceWrapper`'s single `USB-ReadLoop` thread. Outbound commands go through
`AdapterDriver.sendCommand(CommandMapping)`.

The protocol already defined everything needed for problems 2 and 3 — `CommandMapping.SIRI`,
`SIRI_BUTTON_UP`, `PHONE_ANSWER`, `PHONE_HANG_UP`, `PHONE_HOOK_SWITCH`, and
`MediaType.CALL_STATUS` (MediaData subtype 100). **None of them had a caller.** `CALL_STATUS`
was parsed and logged, then discarded. That is the single most important finding in this
document: the adapter side was never the blocker.

---

## 2. Problem 1 — USB permission / default-app selection does not persist

### Two different pieces of platform state

Conflating these is why the symptom is confusing:

| | Per-attach permission | Default-handler association |
|---|---|---|
| Queried by | `UsbManager.hasPermission(device)` | (not queryable by apps) |
| Set by | `IUsbManager.grantDevicePermission` | `IUsbManager.setDevicePackage` |
| Set from | answering the dialog | ticking "Always open …" |
| Stored | in memory | `/data/system/users/<u>/usb_device_manager.xml` |
| Survives detach | **No — dropped by design** | Yes |

An app re-acquiring *permission* after every replug is working as designed and is not a bug.
The reported symptom is the second row failing: the *association* is not taking effect, so
`UsbProfileGroupSettingsManager.deviceAttached()` does not auto-grant and auto-launch.

### The three possible causes, and which one the app owns

**(a) The tick never reached the platform — IN-APP, FIXED.**
*(Mechanism corrected 2026-09-22 — see the banner above: the `onDestroy()` save point is right
for Android 12, but a covering window makes the dialog unanswerable rather than destroying it.)*
SystemUI's `UsbPermissionActivity` reads its checkbox and calls `setDevicePackage` from
`onDestroy()`, and only for a positive dismissal. If something else takes window focus first,
the activity is destroyed and the tick is silently discarded. Carlink was doing this to
itself: on the USB attach path `MainActivity` calls `launchCarAppActivity()`, which starts
`CarAppActivity` in a new task and then re-fronts itself with `FLAG_ACTIVITY_REORDER_TO_FRONT`
— both while the permission dialog was up. Separately, five independent call sites could each
start a connect and therefore each raise a *second* dialog, and a second dialog destroys the
first with the same effect.

**(b) The Auto Box changes USB identity between boots — IN-APP IF IT HAPPENS.**
The association is keyed on a `DeviceFilter` built from the descriptor (vendor id, product id,
device class/subclass/protocol, manufacturer, product, serial). If the box enumerates
differently than it did when the box was ticked, the saved record cannot match. The app cannot
repair the record, but it *can* make every identity claimable by widening `KnownDevices` and
`res/xml/usb_device_filter.xml` — and it can prove whether this is happening at all, which is
what `UsbDeviceIdentity` + `UsbAuthorization.recordIdentity` now do.

**(c) The head unit does not persist `usb_device_manager.xml` — NOT SOLVABLE IN-APP.**
Some head units mount `/data/system/users/<u>/` such that the file does not survive a power
cycle, or wipe it on boot. There is no supported API for an app to read, write or repair it:
`setDevicePackage` is on `IUsbManager` behind the `MANAGE_USB` signature permission, and the
file itself is SELinux-protected. Reflection onto `IUsbManager` and direct file editing are
both blocked *and* would be exactly the "hidden, unsafe, unsupported permission manipulation"
that was ruled out.

### How to tell them apart from the logs

Every connect attempt now emits one `[USB_AUTH]` line with the full descriptor and how the
process was started, plus a verdict against the previous run:

```
[USB_AUTH] Auto Box identity: VID=0x1314 PID=0x1520 cls=255/255/255 mfr=… product=… serial=…
           ifaces=1[255/255/255] launchedByAttachIntent=false
           (attachLaunches=0 manualLaunches=7 prompts=7)
[USB_AUTH] Descriptor identical to previous run — …
```

Read it as:

- `Descriptor CHANGED since previous run` → **cause (b)**. The listed fields tell you which
  identity to add to `usb_device_filter.xml` and `KnownDevices`.
- `Descriptor identical` **and** `launchedByAttachIntent=false` on every boot, with
  `attachLaunches` stuck at 0 while `prompts` climbs → **cause (c)**. The descriptor is stable
  and the platform still never routes the attach to us, which means the association is not
  being retained by the head unit. Nothing further can be done from the app.
- `launchedByAttachIntent=true` → the association **is** working. A prompt in this state is
  just the per-attach permission, which is normal and unavoidable.

### What changed in the app

- `launchCarAppActivity()` defers, via `UsbAuthorization.DialogListener`, while the permission
  dialog is visible, and re-checks before the `REORDER_TO_FRONT` bring-back. This is the
  actual fix for cause (a) — callback-driven, no timeout, because there is no bound on how
  long a driver takes to read a dialog.
- `UsbDeviceWrapper.requestPermission` is serialized on `UsbAuthorization.permissionMutex` and
  re-checks `hasPermission` under the lock, so concurrent connects share one dialog instead of
  stacking two.
- `CarlinkManager.start()` drops (does not queue) a second concurrent attempt.
- A runtime `ACTION_USB_DEVICE_ATTACHED` receiver in `MainActivity` routes to the existing
  idempotent `CarlinkManager.onUsbDeviceAttached()`. Previously the only attach signal was the
  manifest intent-filter, which the platform only delivers *once the association works* — so
  the two failures compounded: the association is what is broken, so the app never learned the
  adapter came back. The receiver is runtime-registered rather than manifest-declared on
  purpose; a manifest receiver would also cause a cold start on attach, racing the system's own
  attach-launch.
- `onNewIntent` now routes through `onUsbDeviceAttached()` too, instead of launching
  `manager.start()` on an ad-hoc `CoroutineScope(Dispatchers.IO)` that outlived the Activity.
- The onCreate wait before the cluster launch is bounded (`withTimeoutOrNull`). The previous
  unbounded poll waited forever for a state change that never comes when no adapter is
  plugged in, silently skipping cluster binding on an adapter-less boot.

### What CANNOT be fixed in the app

| Requirement | Why it is off-app |
|---|---|
| Write/repair the default-handler association | `IUsbManager.setDevicePackage` needs `android.permission.MANAGE_USB` (`signature`). Requires platform signing or `/system/priv-app/` + a privapp allowlist entry. |
| Make `usb_device_manager.xml` survive a power cycle | Head-unit image / vendor storage behaviour. |
| Grant permission without any dialog | Same `MANAGE_USB` gate. |
| Stop the per-attach permission from being dropped on detach | Deliberate AOSP behaviour; not configurable. |

If persistent authorization is a hard requirement, the supported route is to ship Carlink as a
privileged app: install to `/system/priv-app/Carlink/`, add
`<privapp-permissions package="…"><permission name="android.permission.MANAGE_USB"/></privapp-permissions>`
to `/etc/permissions/`, and it can then call `setDevicePackage` itself. That is an AAOS image
change, not an application change.

---

## 3. Problem 2 — steering-wheel voice button does not invoke Siri

### Why the key never arrived

On AAOS the wheel's voice key does **not** travel the normal input pipeline. `CarInputService`
receives it directly from `InputHalService` and handles it itself
(`packages/services/Car/service/…/CarInputService.java`):

```
handleVoiceAssistKey(KeyEvent)
  ACTION_DOWN → dispatchProjectionKeyEvent(KEY_EVENT_VOICE_SEARCH_KEY_DOWN)
  long press  → dispatchProjectionKeyEvent(KEY_EVENT_VOICE_SEARCH_LONG_PRESS_KEY_DOWN)
              → launchBluetoothVoiceRecognition()
              → launchDefaultVoiceAssistantHandler()
  short press → dispatchProjectionKeyEvent(KEY_EVENT_VOICE_SEARCH_SHORT_PRESS_KEY_UP)
              → launchDefaultVoiceAssistantHandler()
```

The key is never injected into the input pipeline, so **no amount of `dispatchKeyEvent`
handling in an Activity can see it.** There are exactly two sinks:

1. `dispatchProjectionKeyEvent(...)` — i.e. `CarProjectionManager.addKeyEventHandler`, gated on
   `android.car.permission.CAR_PROJECTION` (`signature|privileged`). This is the "register as an
   active projection receiver" option, and a sideloaded APK cannot hold that permission.
2. `launchDefaultVoiceAssistantHandler()` → `AssistUtils.showSessionForActiveService(...)` —
   the user's selected `VoiceInteractionService`. **Public, documented, non-privileged.**

Note the ordering: projection is offered the event *before* Bluetooth voice recognition. That
is why a privileged projection app (Android Auto) gets push-to-talk and this app does not — and
it also explains the reported message. With no projection handler registered and no native
phone paired, `launchBluetoothVoiceRecognition()` has nothing to talk to, and the vendor
handler reports *"Connect a Phone to Use its Feature"*.

### The implemented route

Carlink now declares a `VoiceInteractionService` so it can be selected as the vehicle's digital
assistant. When the wheel's voice button is pressed, AAOS opens
`CarlinkVoiceInteractionSession`, which forwards a Siri tap to the live CarPlay session and
immediately hides itself. No UI, no recognition, no audio capture of its own — the microphone
during a Siri session is already owned by `MicrophoneCaptureManager`, driven by the adapter's
inbound `AUDIO_SIRI_START`, and opening a second capture path would fight it for the device.

Short vs. long press: `CarInputService` marks the long-press case with
`android.car.projection.PUSH_TO_TALK` in the show arguments. Both are currently forwarded as
the same Siri tap, deliberately — this entry point is a one-shot notification with no release
edge, so a true hold cannot be represented without inventing a timeout, and CarPlay's own tap
behaviour already leaves Siri listening until the user finishes speaking. The flag *is* logged,
so a vehicle capture shows which press style arrived; that is the evidence needed before
treating them differently.

The key-event path (`MainActivity.dispatchKeyEvent` → `VehicleKeyRouter`) is kept for head units
that *do* dispatch `KEYCODE_VOICE_ASSIST` to the foreground window. There it has real down/up
edges and forwards `SIRI` / `SIRI_BUTTON_UP` individually, which is what makes a hold behave as
push-to-talk. The two routes cannot double-fire: if `CarInputService` consumed the key, no
window ever sees it.

**This requires a one-time user action** and is inert until then: *Settings → Apps → Default
apps → Digital assistant app → "Carlink (Siri via CarPlay)"*. It replaces the vehicle's
assistant for *all* voice-button presses. That is a real trade and it is documented in the
README rather than hidden behind a silent default. With no session live,
`VoiceAssistBridge.requestSiri` returns false and the session closes having done nothing — it
does not fall back to another assistant and does not show a "listening" affordance.

---

## 4. Problem 3 — hang-up button does not end a CarPlay call

### Root cause

Two independent faults:

1. **The app had no idea whether a call existed.** `CALL_STATUS` was logged and discarded, so
   there was no call state to be context-aware about.
2. **The key mapping owned the policy.** `KEYCODE_ENDCALL` mapped unconditionally to
   `PHONE_HANG_UP` and `dispatchKeyEvent` returned `true` for every mapped key. So outside a
   call the app both consumed the key — killing the vehicle's mute — and forwarded a
   meaningless hang-up. "Hang-up mutes audio" is the *vehicle* still doing its own thing on a
   head unit where the key never reached the app at all; where it did reach the app, the app
   was swallowing mute.

### The implemented model

`CallStateTracker` maintains the call state from two sources with deliberate precedence:

- **`CALL_STATUS` (MediaData subtype 100)** — authoritative. Only source carrying direction,
  which is what distinguishes *reject an inbound ring* from *cancel an outbound dial*.
- **Call-audio commands** (`AUDIO_INCOMING_CALL_INIT`, `AUDIO_PHONECALL_START`,
  `AUDIO_PHONECALL_STOP`) — fallback for firmware that does not emit `CALL_STATUS`. These
  already drive mic capture, so they are known to arrive.

`AUDIO_PHONECALL_STOP` is allowed to override `CALL_STATUS` and clear to `IDLE`. The asymmetry
is intentional: a missed "call ended" is the one failure that wedges the end-call button into
stealing the vehicle's mute forever, whereas clearing early costs at most one keypress
reverting to mute. `RINGING`/`DIALING`/`DISCONNECTING` additionally age out after two minutes
(`ACTIVE` is exempt — calls legitimately run for hours). State is reset at every session
teardown; a call cannot outlive its session.

`VehicleKeyRouter` then applies the policy:

| Key | No projection | No call / IDLE | RINGING | ACTIVE | DIALING | DISCONNECTING | UNKNOWN |
|---|---|---|---|---|---|---|---|
| End-call | pass through | pass through (**mute preserved**) | `PHONE_HANG_UP` (reject) | `PHONE_HANG_UP` | `PHONE_HANG_UP` (cancel) | pass through | pass through |
| Call | pass through | pass through | `PHONE_ANSWER` | pass through | pass through | pass through | `PHONE_HOOK_SWITCH` |
| Hook | pass through | pass through | `PHONE_ANSWER` | `PHONE_HANG_UP` | `PHONE_HANG_UP` | pass through | `PHONE_HOOK_SWITCH` |
| Voice | pass through | `SIRI` / `SIRI_BUTTON_UP` on down/up | ← same | ← same | ← same | ← same | ← same |

Three rules hold throughout: the vehicle keeps every key it would otherwise own when Carlink
is not projecting; one physical press produces one action (auto-repeat swallowed, 600 ms
call-command debounce); and a key-up always mirrors its key-down's decision, so a vehicle
gesture never sees a down without its up.

`UNKNOWN` (no call information at all on this session) forwards `PHONE_HOOK_SWITCH` rather
than guessing — the phone is the only side that knows, and the protocol has a command for
exactly that.

**Android Telecom is not used.** The call belongs to the iPhone, inside the CarPlay session;
it is never registered with `TelecomManager` and this app holds no `InCallService`. Calling
Telecom APIs would act on a different call or on nothing.

---

## 5. Problem 4 — is native phone registration required?

**No.** The assumption is understandable — *"Connect a Phone to Use its Feature"* is literally
the vehicle saying it wants a phone — but it is the wrong conclusion. That message comes from
`CarInputService.launchBluetoothVoiceRecognition()` finding no HFP device, and it appears only
because the two *earlier* sinks in the chain were empty. Filling the third sink (the digital
assistant) resolves it without any phone registration.

Of the options considered:

- **Register as an active projection receiver** — correct mechanism, unavailable: needs
  `android.car.permission.CAR_PROJECTION` (`signature|privileged`).
- **Forward vehicle input directly to the Auto Box** — done, for head units that dispatch the
  keys to the window.
- **Expose CarPlay call state via a supported projection integration** — same privileged gate.
- **Integrate with AAOS Telecom** — would require a real `ConnectionService`/`InCallService`
  integration and a call actually registered with Telecom. It is not, and faking one is
  exactly the fabrication that was ruled out.
- **Platform/vendor bridge between `CarInputService` and Carlink** — a genuine AAOS image
  change; see below.
- **Register as a Bluetooth phone / inject call records / spoof HFP** — rejected. Requires
  system privileges, falsifies telephony state, and would need the phone paired to the
  vehicle, which the constraints forbid.

---

## 6. Files

### New

| File | Purpose |
|---|---|
| `usb/UsbDeviceIdentity.kt` | Descriptor snapshot in the exact fields the platform keys the association on, plus `diff()` |
| `usb/UsbAuthorization.kt` | Permission-dialog gate, request serialization, cross-boot identity diagnostics |
| `phone/CallState.kt` | `CallState` / `CallDirection` + wire decoding |
| `phone/CallStateTracker.kt` | Call state from `CALL_STATUS` + audio-command fallback |
| `input/VehicleKeyRouter.kt` | The policy: action × session × call state → forward / swallow / pass through |
| `input/VoiceAssistBridge.kt` | Process-wide Siri entry point for callers that cannot hold a `CarlinkManager` |
| `voice/CarlinkVoiceInteractionService.kt` | Makes Carlink selectable as the digital assistant |
| `voice/CarlinkVoiceInteractionSessionService.kt` | Session factory (framework requirement) |
| `voice/CarlinkVoiceInteractionSession.kt` | Receives the voice press, forwards a Siri tap, hides |
| `voice/CarlinkRecognitionService.kt` | Stub; required by `VoiceInteractionServiceInfo` |
| `res/xml/voice_interaction_service.xml` | Assistant descriptor |
| `res/xml/recognition_service.xml` | Recognition-service descriptor |

### Modified

| File | Change |
|---|---|
| `input/SteeringWheelKeyMapper.kt` | Emits semantic `Action`s instead of `CommandMapping`; policy moved out |
| `CarlinkManager.kt` | Idempotent `start()`; identity recording; `CALL_STATUS` + call-audio → tracker; `routeVehicleKey` / `invokeSiriTap`; `VoiceAssistBridge` registration; input+call reset at every teardown |
| `MainActivity.kt` | Attach receiver; dialog-aware cluster launch; bounded settle wait; `dispatchKeyEvent` delegates to the router and honours pass-through; attach-intent marker |
| `usb/UsbDeviceWrapper.kt` | Serialized permission requests; dialog visibility signalling; pre-request state logging |
| `AndroidManifest.xml` | Three voice-interaction service declarations |
| `res/values/strings.xml` | `assistant_service_label` |

No changes to video, audio routing, touch, media metadata, or the adapter handshake.

---

## 7. Tests

`app/src/test/kotlin/…` — 54 tests, all passing:

- `input/SteeringWheelKeyMapperTest` — keycode coverage, press-direction preservation, and the
  negative cases that matter (volume and media keys must stay unmapped).
- `input/VehicleKeyRouterTest` — the whole policy table: no-session pass-through, Siri
  press/hold/release, release-after-session-death, every call state for every call key,
  debounce, auto-repeat, and reset.
- `phone/CallStateTrackerTest` — wire decoding, direction carry-forward, source precedence,
  the `AUDIO_PHONECALL_STOP` override, transient-state ageing, and reset.
- `usb/UsbDeviceIdentityTest` — drift detection, the serial-permission false-positive guard,
  and a consistency check that `KnownDevices` and `usb_device_filter.xml` agree (a pair in one
  but not the other yields a device the app connects to but can never be the default handler
  for, i.e. a prompt that can never be made to stop).

### Validation actually performed

The authoring environment has **no Android SDK and no Windows Gradle wrapper**
(`gradlew.bat` is absent; only the POSIX `gradlew` is checked in), so `gradlew test` could not
be run here. Instead the pure-logic sources and their tests were compiled and executed against
a standalone Kotlin 2.1.20 compiler with minimal stand-ins for the handful of platform symbols
involved (`android.view.KeyEvent` constants, the `UsbDevice`/`UsbInterface` getters read by
`UsbDeviceIdentity.snapshot`). Those stubs live in `.artifacts/logic-check/` and are **not**
part of the app build. Result: clean compile, 54/54 tests pass.

`gradlew test` should still be run on a machine with the SDK before shipping — the Android-
coupled files (`CarlinkManager`, `MainActivity`, `UsbDeviceWrapper`, the voice services) were
not compiled here.

**Verified by test:** everything downstream of "a key arrived" — mapping, policy, debounce,
call-state synthesis, descriptor diffing.
**Requires hardware:** everything upstream — whether the key arrives at all, whether the
adapter acts on `SIRI` / `PHONE_HANG_UP`, and whether the head unit persists the USB
association.

---

## 8. On-vehicle validation checklist

Enable file logging with the USB, PHONE, ADAPTR and MIC tags before starting.

### USB lifecycle

| # | Step | Expect |
|---|---|---|
| 1 | Fresh install, plug in Auto Box | One permission dialog. `[USB_AUTH] Permission dialog shown (prompt #1…)`. No `CarAppActivity` launch until it is answered. |
| 2 | Tick "Always open Carlink", Allow | `[USB_AUTH] Permission dialog closed`, then `[CLUSTER] … resuming deferred launch`. Session comes up. |
| 3 | Unplug / replug | `[USB_ATTACH]` line. Prompt may reappear (per-attach permission — expected). Compare the two `[USB_AUTH] Auto Box identity` lines. |
| 4 | Key off → key on | If the association held: `[USB_AUTH] Launched by USB attach intent`. If not, record the verdict line — that is the cause-(b)-vs-(c) answer. |
| 5 | Full AAOS reboot | As #4. |
| 6 | Force-stop Carlink, replug | Attach receiver is gone with the process; the system launches the app only if the association holds. |
| 7 | Deny the permission | One `denied` line, no retry storm, no crash. |
| 8 | Unplug during "Initializing" | Clean teardown, reconnect backoff, no orphaned read loop. |
| 9 | Plug into a different USB port | Identity line should be **identical** (`deviceName` is deliberately excluded from the descriptor). A diff here is a bug in `UsbDeviceIdentity`. |
| 10 | Power-cycle the Auto Box alone | Watch for a `Descriptor CHANGED` warning — that is the staged-enumeration case. |

### Voice control

Do steps 1–4 **before** changing the assistant setting, to capture the baseline.

| # | Step | Expect |
|---|---|---|
| 1 | Short voice press, no CarPlay | Vehicle's own behaviour, unchanged. |
| 2 | Long voice press, no CarPlay | As #1 (likely *"Connect a Phone…"*). |
| 3 | Short voice press, CarPlay active, Carlink NOT the assistant | Still the vehicle's behaviour. Check for `[KEY]` lines — if any appear, this head unit dispatches the key to the window and the key route works without the assistant setting. |
| 4 | Same, long press | As #3. |
| 5 | Set assistant to "Carlink (Siri via CarPlay)". Short press, CarPlay active | `[VOICE] Assistant session shown: source=wheel-short-press` then `[KEY] Siri tap … SIRI sent=true`. **Siri opens on the CarPlay display.** |
| 6 | Long press, CarPlay active | Same but `source=wheel-long-press`. |
| 7 | Press with no phone connected | `[VOICE] Siri not invoked — no active CarPlay session`. Nothing on screen. No fake "listening" UI. |
| 8 | Hold the button ~5 s | On the assistant route, one tap only — no repeats. |
| 9 | Unplug the phone mid-Siri | `SIRI_BUTTON_UP` still sent if the key route is in use; no stuck mic. |
| 10 | Volume, mute, track skip | Completely unaffected in every state above. |

### Call control

| # | Step | Expect |
|---|---|---|
| 1 | Hang-up press, no call | **Vehicle mutes, as before.** `[KEY] … PassThrough: no CarPlay call in progress`. |
| 2 | Incoming call → hang-up | `[CALL_STATUS] RINGING INCOMING` then `PHONE_HANG_UP … rejecting`. Call is rejected, phone stops ringing. |
| 3 | Incoming call → call/answer key | `PHONE_ANSWER`. Call connects. |
| 4 | Active call → hang-up | `PHONE_HANG_UP … hanging up active`. Call ends. |
| 5 | Outgoing, still dialing → hang-up | `PHONE_HANG_UP … cancelling outgoing`. |
| 6 | Far end hangs up, then press hang-up | State is `IDLE`; press must fall through to mute (#1 behaviour). |
| 7 | Unplug the Auto Box mid-call, then press | Pass-through. No command to a dead session. |
| 8 | Press hang-up 5× rapidly during a call | Exactly one `PHONE_HANG_UP`; the rest `Swallow: call command debounced`. |
| 9 | Call on hold, if the phone supports it | Record what `[CALL_STATUS]` reports — hold has no distinct wire value today and is currently seen as `ACTIVE`. |
| 10 | Whole sequence again with the assistant setting enabled | No interaction between the two features. |

If **no `[KEY]` lines appear at all** in the call tests, this head unit does not dispatch the
wheel's call keys to applications. That is the `CarInputService` / vendor-input-mapping case
and is not fixable in the app — see below.

---

## 9. Platform changes that would be required for the rest

None of these are application changes. Listed precisely so the boundary is unambiguous.

| Goal | Requirement |
|---|---|
| Persistent USB authorization with no prompt | `android.permission.MANAGE_USB` (`signature`). Install to `/system/priv-app/` + privapp-permissions allowlist entry, or platform-sign the APK. Then call `IUsbManager.setDevicePackage` directly. |
| `usb_device_manager.xml` surviving power cycles | Head-unit image / vendor storage fix. |
| Wheel voice button without changing the assistant setting | `android.car.permission.CAR_PROJECTION` (`signature|privileged`) + `CarProjectionManager.addKeyEventHandler`. Gets the event *before* Bluetooth and before the assistant, and gets true push-to-talk semantics. |
| Wheel call keys reaching the app at all | Either `android.car.permission.CAR_MONITOR_INPUT` (`signature|privileged`) + `CarInputManager.requestInputEventCapture`, or a vendor change to the Vehicle HAL / input mapping so the end-call key is emitted as `KEYCODE_ENDCALL` into the Android pipeline instead of being consumed by the vendor layer as mute. |
| CarPlay call state visible to the vehicle's native UI | A privileged projection or Telecom integration. Not reachable from an ordinary app, and not attempted. |

---

## 10. Known limitations

- The assistant route requires a **one-time manual setting change** and takes over the voice
  button for all presses, including when Carlink is not running. This is inherent to
  `VoiceInteractionService` — it is the whole mechanism, not a side effect.
- Short and long voice presses are currently treated identically on the assistant route. The
  push-to-talk flag is logged; differentiating on it needs vehicle evidence first.
- Held-to-talk works only on the key-event route, which most stock AAOS head units do not
  provide.
- There is no distinct wire value for a **held** call, so a held call presently reads as
  `ACTIVE` and hang-up would end it rather than resume it.
- `CALL_STATUS` availability depends on adapter firmware. Where it is absent the tracker falls
  back to call audio, which cannot express direction or dialing — so on that firmware the
  end-call key rejects and hangs up identically (which the adapter's `PhoneHungUp` handles
  correctly anyway) and the answer key falls back to `PHONE_HOOK_SWITCH`.
- The permission-dialog visibility flag is set around this app's *own*
  `requestPermission` call. A dialog raised by the platform's attach flow (rather than by us)
  is not observable, so the focus deferral cannot cover that case. It is the less common one:
  the platform only raises it when it is already launching us, and it does not launch a second
  activity over itself.
- USB permission is dropped on detach by design. A prompt after a physical replug is **not**
  the reported bug and cannot be removed without `MANAGE_USB`.
