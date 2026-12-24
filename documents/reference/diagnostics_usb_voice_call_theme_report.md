# Carlink investigation report: diagnostics, USB permission persistence, steering-wheel voice, hang-up, and day/night

| | |
|---|---|
| Date | 2026-09-22 |
| Build described | `com.<OWNERAPPID>.carplayfull`, versionName 1.0.0, versionCode 155 (`app/build.gradle.kts`) |
| Scope | The whole repository as extracted on 2026-09-22. The archive already contained a first fix attempt dated 2026-09-21; nothing in it was taken on trust. |
| Device access | None. No head unit, emulator, ADB connection, Firebase console or Android SDK was available. |

> **Read §28 first.** Build 156 could not connect: the USB permission dialog closed by itself, the app showed "USB permission denied", and the cycle repeated. The permission-flow changes this report first presented as the fix for Defect 1 (the platform-grant wait, the request without a 30 s timeout, and the attach replay) have been removed, and the connection path is back to the archive's behaviour. Sections 1, 7–10, 15, 16, 19 and 21–24 have been corrected to match.
>
> **Then §29.** Outside research (the upstream project, another Carlink fork on gminfo3.7, the Auto Box firmware notes and GM's support pages) led to four follow-up changes: the first connection attempt survives a screen resize, adapter silence is measured instead of counted, Reset Cluster no longer tears down the media session, and the diagnostics record which car media services reach Carlink. §29 also gives GM's head-unit reboot to use after each install.

## How to read this report

Every conclusion carries exactly one evidence label.

| Label | Meaning in this report |
|---|---|
| **Verified by code** | Read in this repository or in AOSP source, and the code path is unambiguous. |
| **Verified by build output** | Compiled, unit-tested, or both, in the off-repo harness described in §19. |
| **Verified at runtime** | Observed on a running device. No conclusion in this report has this label. |
| **Verified by device logs** | Seen in logs taken from a device. No conclusion in this report has this label. |
| **Likely but not yet verified** | The best explanation of the evidence; the vehicle has to confirm it. |
| **Blocked by missing platform access** | Needs GM's system image, overlays, or access to the Firebase console. |
| **Blocked by missing hardware access** | Needs the vehicle, its head unit and the Auto Box. |
| **Requires vendor or firmware support** | Cannot be fixed by an app inside Android's permission model. |

**AOSP references.** gminfo3.7 head units run Android Automotive 12 (API 32) and the GM VCU runs Android 14 (`documents/revisions.txt`, README). Citations give the Android 12.1 source first, written with a `12` suffix (for example `PhoneWindowManager12.java:3603`), then the Android 14 equivalent. The files were fetched from android.googlesource.com release branches during the investigation. The exact release tag was not recorded, so line numbers can differ by a few lines on another tag. GM's own overlays and apps were not available.

**"The archive"** means the code as extracted, including the 2026-09-21 attempt. **"This change set"** means the edits in §15. Statements about the archive's code before this change set come from reading it at the start of the investigation. That copy was not kept, so each such statement points to where the finding is now recorded in the code.

---

## 1. Executive summary

Nothing in this report has been observed on the vehicle. The root causes below are verified in code. Whether each one is *the* cause on the owner's head unit is not verified, and the app now records the evidence needed to decide.

**Defect 0: no Crashlytics reports and no diagnostics.**
- In release builds, logged errors never reached Crashlytics. The logger applied its verbosity filter before the Crashlytics hook, and release builds default to the `SILENT` preset. **[Verified by code]**
- Every Crashlytics call was wrapped in an empty `catch`, so a Firebase that never initialized failed without a trace. **[Verified by code]**
- There was no persistent local log, so nothing could be inspected when Crashlytics was silent. **[Verified by code]**
- Two external explanations remain open. The repository has no `google-services.json` (it is gitignored), so the Firebase project an APK reports to depends on who built it. **[Blocked by missing platform access]** Crashlytics also uploads a recorded report only on a later app launch with a working network. **[Blocked by missing hardware access]**
- Fixed with three diagnostic layers: logcat `CL.*` tags; a bounded, crash-tolerant, redacted on-device journal with support-bundle export; and Crashlytics tagged with a per-launch diagnostic session ID. A Diagnostics tab shows Firebase status in every build. The Crashlytics proof controls, including the forced crash, exist only in debug builds.
- **Crashlytics delivery is not proven.** **[Blocked by missing hardware access]**

**Defect 1: "Allow Carlink to access Auto Box? / Always open Carlink when Auto Box is connected" keeps coming back.**
- That dialog is SystemUI's USB *permission* dialog. AOSP shows it only when an app calls `UsbManager.requestPermission`. **[Verified by code]** For the Auto Box, the app asking is Carlink. **[Likely but not yet verified]**
- Carlink asked before the platform's own grant arrived. On both AOSP routing paths, the `USB_DEVICE_ATTACHED` broadcast goes out *before* permission is granted to the remembered app. The archive's runtime attach receiver (added by the first attempt) started a connection, and therefore a permission request, as soon as that broadcast arrived. **[Verified by code]**
- On car builds that route USB through AOSP's CarUsbHandler, the "Always open" choice is never read. CarUsbHandler grants and launches on its own schedule, and at boot only after its own rescan. **[Verified by code]** Whether GM uses CarUsbHandler is unknown, but the app now reports it. **[Blocked by missing platform access]**
- In the app, as in the archive, only one request runs at a time and Carlink's own cluster launch never covers the dialog. Every step is now journaled. **[Verified by code]**
- **The recurring prompt is not fixed.** Build 156 also waited up to 8 s for the platform's grant before asking, dropped the 30 s timeout, and replayed attaches that arrived mid-connect. The owner then reported that the dialog closed by itself and the connection looped. Those changes are removed, so the prompt appears on each connection again, as in the archive (§28). That they caused the loop is **[Likely but not yet verified]**.

**Defect 2: the voice button shows "Connect a Phone to Use its Feature" instead of starting Siri.**
- The voice key never reaches an app window. `CarInputService` consumes it and gives it to a registered projection key handler if there is one, otherwise to the default digital assistant. **[Verified by code]**
- The message is not produced by any AOSP code examined. It comes from whichever GM component owns the key today. **[Blocked by missing platform access]**
- Carlink ships a voice interaction service, "Carlink (Siri via CarPlay)", added by the first attempt. When it is selected as the digital assistant, a short press opens its session, which sends CarPlay's Siri button press through the Auto Box. **[Verified by code]**
- Whether this works on the vehicle is not yet known. It cannot work if GM registers a projection key handler, because that handler sees the key first. **[Likely but not yet verified]**

**Defect 3: the hang-up button mutes instead of ending the CarPlay call.**
- If the button sends `KEYCODE_ENDCALL`, Android's window manager consumes it and asks Telecom to end a call. Auto Box CarPlay calls are not Telecom calls, so nothing ends. **[Verified by code]**
- If it sends `KEYCODE_MUTE`, Android 12 delivers it as a media key to the focused window or the media session, and Android 14 consumes it as microphone mute. **[Verified by code]** Which key GM's button sends is unknown. **[Blocked by missing hardware access]**
- For keys that do reach Carlink, a context-aware router answers, rejects or hangs up through the Auto Box, based on CarPlay's own call state. With no call, or an unknown call state, it leaves the key to the vehicle. This change set extends the router to keys Android delivers to Carlink's media session, which is the path whenever Carlink is not in front. **[Verified by build output]**

**Day/night, reported during the investigation as "night/light mode won't change".**
- The archive's implementation had three defects. **[Verified by code]**
  - It wrote the day/night state once, before any phone connected, then suppressed repeats of the same value for the rest of the session.
  - Only the activity listened for changes, and Android does not deliver configuration changes to a stopped activity.
  - It read the activity's configuration, which can be stale.
- Rewritten around a unit-tested policy (`NightModeSync`), with a process-wide listener and a re-send when each phone session starts. **[Verified by build output]**
- Whether GM's head unit publishes day/night through Android's UI mode at all is unknown. **[Blocked by missing hardware access]**

**Wheel media keys (next, previous, play/pause) after build 156.** Another Carlink fork on gminfo3.7 traced the same symptom to its media session being torn down and re-created, and restored the keys by stopping that. In this fork, Settings → Reset Cluster tore the session down the same way; it no longer does (§29). Reinstalling also replaces the session, so restart the head unit after each install: in Park, hold End Call about 20 seconds until the centre display turns off. **[Likely but not yet verified]**

**Build status.** Re-run after the §29 changes: all 89 JVM unit tests pass, and 125 classes (diagnostics, USB, protocol, voice, logging and day/night) compile cleanly against the real Android API 35 and the Firebase and AndroidX jars. The media package, including `MediaSessionManager`, compiles against Media3 1.10.0 in a separate harness, apart from two harness-only errors on unchanged lines (§29). **[Verified by build output]** `CarlinkManager` was only partly type-checked (§19). `MainActivity`, the Compose UI, the manifest merge and R8 were **not** built here, because no Android SDK was available. Run the Gradle build in §24 before installing.

**Next step for the owner:** build and install the `sideloadDebug` variant, run the checklist in §22 in the vehicle, and export the support bundle.

---

## 2. Repository architecture

- The project is a single Android app module `app/` (Kotlin, Jetpack Compose), plus reference documents under `documents/`. **[Verified by code]**
- Build setup: AGP 9.0.0, Kotlin 2.3.10, compile and target SDK 36, minSdk 29. There are two flavors, `sideload` and `play`, each with `debug` and `release`, but `playDebug` is disabled. Release builds are minified with R8 and signed with the debug key (`app/build.gradle.kts:43-51`, `:136-146`). **[Verified by code]**
- Connection chain: the iPhone talks wireless CarPlay to the Auto Box (outside this repository), and the Auto Box talks USB bulk transfers to Carlink. Carlink never uses the vehicle's Bluetooth or Wi-Fi; its only link is USB to the Auto Box. **[Verified by code]**

| Area | Main files | Responsibility |
|---|---|---|
| Process start | `CarlinkApplication.kt` (new) | Starts the journal and Crashlytics before any component runs; records the previous session's outcome. |
| UI host | `MainActivity.kt` | Compose UI; USB attach intent and runtime attach receiver; window key dispatch; cluster launch. |
| Session | `CarlinkManager.kt` | Session state machine, adapter driver, audio, video and microphone, key routing, call state, day/night. |
| Protocol | `protocol/` | Adapter framing and commands (`CommandMapping`: `SIRI`=5, `SIRI_BUTTON_UP`=6, `ENABLE_NIGHT_MODE`=16, `DISABLE_NIGHT_MODE`=17, `PHONE_ANSWER`=300, `PHONE_HANG_UP`=301). |
| USB | `usb/UsbDeviceWrapper.kt`, `usb/UsbAuthorization.kt`, `usb/UsbDeviceIdentity.kt`, `usb/UsbPlatformInfo.kt` (new) | Opening the device, requesting permission, device identity and drift. |
| Input | `input/SteeringWheelKeyMapper.kt`, `input/VehicleKeyRouter.kt`, `input/VoiceAssistBridge.kt` | Key-to-intent mapping and the context-aware call and voice policy. |
| Phone state | `phone/CallState.kt`, `phone/CallStateTracker.kt` | CarPlay call state from the adapter's `CALL_STATUS` frames. |
| Voice | `voice/CarlinkVoiceInteractionService.kt`, `…Session.kt`, `VoiceShowFlags.kt` (new) | The digital assistant entry point that turns a voice-key press into a CarPlay Siri press. |
| Media | `media/MediaSessionManager.kt` | Media3 library session (app-scope singleton); media-button keys. |
| Day/night | `platform/NightModeSync.kt` (new) | When to send day/night to the adapter. |
| Diagnostics | `diagnostics/` (13 new files) | Journal, Crashlytics wrapper, redaction, snapshot, support bundle. |
| Logging | `logging/Logger.kt` | Existing log presets; error forwarding fixed. |
| UI | `ui/settings/DiagnosticsTab.kt` (new), `SettingsTab.kt`, `LogsTab.kt`, `ui/SettingsScreen.kt`, `ui/MainScreen.kt` | Diagnostics screen and settings plumbing. |

## 3. Process and lifecycle map

- Carlink runs as one process: no component declares `android:process`. **[Verified by code]**
- No component is `directBootAware`, so Carlink, and Crashlytics with it, starts only after the user unlocks. **[Verified by code]**
- Startup order: `FirebaseInitProvider` (a merged content provider that runs before `Application.onCreate`), then `CarlinkApplication.onCreate` → `Diagnostics`. That step:
  - opens the journal and reads the previous session's final state;
  - initializes and checks Crashlytics;
  - installs the uncaught-exception capture;
  - on API 30 and later, reads the platform's process-exit records;
  - journals `LIFECYCLE process_start`, `LIFECYCLE previous_session` and `FIREBASE status`.

  **[Verified by code]**
- Components that can start the process:
  - the launcher, which starts `MainActivity`;
  - the USB attach intent, whose target is `MainActivity`;
  - the media browser service, bound by Media Center;
  - the cluster `CarAppService`, bound by the Templates Host;
  - the voice interaction service, which the system binds while Carlink is the selected assistant.

  **[Verified by code]**
- Session states are `DISCONNECTED` → `CONNECTING` → `DEVICE_CONNECTED` → `STREAMING`. Carlink treats a phone as projecting only in `DEVICE_CONNECTED` or `STREAMING` with a known phone type (`CarlinkManager.isProjectionActive`). **[Verified by code]**
- On headless-system-user builds, user 0 has no UI and apps run as the foreground user. Carlink records its Android user and the headless mode at start (`running_as_headless_system_user`). Whether the owner's unit runs in this mode is unknown. **[Blocked by missing hardware access]**
- USB permission lasts for one attachment only. The platform drops it when the device detaches (`UsbHostManager12.java:448`; 14: `UsbHostManager.java:500`), so every attach needs a fresh grant, from the platform or from a prompt. **[Verified by code]**

## 4. Firebase and Crashlytics audit

| # | Check | Finding | Evidence |
|---|---|---|---|
| 1 | Plugins | `com.google.gms.google-services` 4.5.0 and `com.google.firebase.crashlytics` 3.0.8 applied (`build.gradle.kts:8-9`, `app/build.gradle.kts:6-7`). | **[Verified by code]** |
| 2 | Libraries | Firebase BoM 34.19.0: `firebase-crashlytics`, `firebase-analytics` (`app/build.gradle.kts:214-216`). | **[Verified by code]** |
| 3 | `google-services.json` | Not in the repository; ignored by `.gitignore:75`. The builder's copy decides the Firebase project and app. | **[Verified by code]** |
| 4 | Which Firebase project the installed APK reports to | Unknown from the repository. The Diagnostics tab shows the project ID and app ID baked into the running build. | **[Blocked by missing platform access]** |
| 5 | Package match | The google-services plugin picks the client entry for `com.<OWNERAPPID>.carplayfull` and should fail the build without one. This plugin behaviour was not exercised here. | **[Likely but not yet verified]** |
| 6 | Initialization | Automatic, through `FirebaseInitProvider`. `CrashReporter.initialize` checks the `google_app_id` resource, `FirebaseApp.getApps`, and tries `initializeApp` as a fallback. It reports `NOT_CONFIGURED` or `INIT_FAILED` with a reason instead of hiding it, and this code compiles against the real Firebase API. | **[Verified by build output]** |
| 7 | Collection switches | No `firebase_crashlytics_collection_enabled` meta-data, and no call to `setCrashlyticsCollectionEnabled` or `setDataCollectionDefaultEnabled`. Automatic collection is on, in debug and release. | **[Verified by code]** |
| 8 | Processes | Single process, so there is no wrong-process initialization. | **[Verified by code]** |
| 9 | Direct boot | Not direct-boot aware, so nothing runs before unlock. | **[Verified by code]** |
| 10 | Network permission | `INTERNET` and `ACCESS_NETWORK_STATE` are now declared explicitly (`AndroidManifest.xml:18-19`). The Firebase libraries also merge them in, but the merged manifest was not built here. | **[Likely but not yet verified]** |
| 11 | Obfuscation | Release is minified. `-keepattributes SourceFile,LineNumberTable` and `-keepnames class * extends java.lang.Throwable` (`proguard-rules.pro:160-161`) keep stack traces readable. The Crashlytics plugin uploads the mapping file for minified variants. | **[Likely but not yet verified]** |
| 12 | Native code | No `.so`, CMake or NDK configuration, so native symbol upload does not apply. | **[Verified by code]** |
| 13 | Error paths | Every Crashlytics call goes through `CrashReporter`. A failure is journaled (`FIREBASE status`, `ERROR nonfatal_not_reportable`), never swallowed. | **[Verified by code]** |
| 14 | Identity and keys | The user ID is the diagnostic session ID (`DS-yyyyMMdd-HHmmss-xxxx`). Keys: `diag_session_id`, `app_version`, `app_version_code`, `build_type`, `flavor`, `application_id`, `process`, `android_user`, `sdk_int`, `os_build`, plus state keys such as `is_phone_call_active`, `launched_by_attach`, `night_mode_sent`. | **[Verified by code]** |
| 15 | Volume | At most 6 non-fatals per process and one per key every 10 minutes (`NonFatalRateLimiter`), which stays under Crashlytics' 8-per-session limit and leaves room for a proof event. | **[Verified by build output]** |
| 16 | Google Play services | Crashlytics does not need it. The snapshot reports whether it is present (`<queries>` entry added). | **[Verified by code]** |

## 5. Why reports were not being sent

1. **Logged errors never became non-fatals in release builds.** The logger's error-to-Crashlytics hook ran after the verbosity filter, and release builds default to `SILENT`, which disables every tag. The hook now runs before the filter; see the comment at `Logger.kt:293-297`. **[Verified by code]**
2. **Reporting failures were invisible.** Each Crashlytics call sat in an empty `catch`, so an uninitialized Firebase, or a build without Firebase resources, produced nothing and said nothing. `CrashReporter` replaces those calls and journals its state and every refusal. **[Verified by code]**
3. **Nothing local existed to fall back on.** Without a persistent log, a silent Crashlytics left no evidence at all. **[Verified by code]**
4. **Upload timing.** Crashlytics sends a non-fatal on the next launch of the app, and a crash when the app next starts, in both cases only with a working network. A head unit that keeps Carlink alive for days, or has no data connection, delays or blocks every report. **[Likely but not yet verified]**
5. **Possibly the wrong Firebase project.** Because `google-services.json` is not in the repository, an APK built by someone else reports to that builder's project. **[Blocked by missing platform access]**
6. **Ruled out:**
   - Wrong-process initialization, because there is one process. **[Verified by code]**
   - Collection switched off, because no flag or call does that. **[Verified by code]**
   - Missing native symbols, because there is no native code. **[Verified by code]**
7. **Not ruled out:** DNS, TLS, proxy or firewall denial on the head unit's network. The Diagnostics tab's probe tests `connectivitycheck.gstatic.com/generate_204`, `firebase-settings.crashlytics.com`, `crashlyticsreports-pa.googleapis.com` and `firebaseinstallations.googleapis.com` for DNS, TLS and HTTP. **[Blocked by missing hardware access]**

## 6. Proof that Crashlytics works, or why it cannot be shown here

**Status: not proven.** No device and no console access were available, so no report could be generated or looked up. **[Blocked by missing hardware access]**

Crashlytics counts as proven only when all of the following hold:
- a controlled non-fatal appears in the correct Firebase app, or a controlled fatal appears after a restart;
- the diagnostic session ID is visible on that report;
- the app version and package on the report match the installed build.

An initialization that does not throw is **not** proof.

What the debug build provides for the proof (Settings → Diagnostics → "Crashlytics proof (debug build)"):

| Control | What it does | Journal record |
|---|---|---|
| Record proof non-fatal | Sets the custom key `diag_proof_id` to `<session>-P<n>`, logs `[DIAG_PROOF] <id>`, and calls `recordException(DiagnosticProofException)`. | `DIAG crashlytics_proof_recorded` |
| Check unsent reports | `checkForUnsentReports()` with a 10 s timeout. | `DIAG unsent_reports_check` |
| Send unsent reports | `sendUnsentReports()`. It only has an effect when automatic collection is off; the tab says so. | `DIAG send_unsent_reports` |
| Force test crash | Asks for confirmation, arms a marker, flushes the journal, and throws on the main thread. `CrashReporter.forceTestCrash` refuses to run unless `BuildConfig.DEBUG` is true. | `DIAG test_crash_armed`, then `DIAG restarted_after_test_crash` on the next launch |

The status rows appear in every build: package, version, build type, Firebase project ID, app ID, sender ID, whether the API key is present (never its value), Crashlytics state, whether collection is enabled, and "saw a crash last run".

Evidence that would locate a failure without the console:
- **`Crashlytics state` is `NOT_CONFIGURED`:** the APK was built without Firebase resources.
- **The probe fails:** a network problem.
- **Unsent reports stay `true` across launches with internet:** the upload is blocked.
- **Correct IDs, `READY`, probe OK, but nothing in the console:** you are looking at the wrong console project or app.

## 7. Local logging architecture

Crashlytics is one layer, not the logging system.

**Layer 1: logcat.** Every journal record is mirrored to logcat under the tag `CL.<CHANNEL>`: `CL.LIFECYCLE`, `CL.SESSION`, `CL.USB`, `CL.USB_AUTH`, `CL.INPUT`, `CL.VOICE`, `CL.CALL`, `CL.AUDIO`, `CL.ADAPTER`, `CL.THEME`, `CL.FIREBASE`, `CL.DIAG`, `CL.ERROR`. The existing `Logger` tags are unchanged. **[Verified by code]**

**Layer 2: the persistent journal (`DiagnosticJournal`).** **[Verified by code]**
- **Storage:** `filesDir/diagnostics/journal.<n>.log`, in app-private credential-encrypted storage, plus `session.state`.
- **Bounded:** 4 segments of 256 KB each, about 1 MB in total. The oldest segment is deleted on rotation.
- **Never blocks the caller:** `record()` formats the line and hands it to one writer thread through a queue of 4096 entries. When the queue is full, records are dropped and counted (`journal_overflow dropped=N`); the caller never waits.
- **Durability:** batches of up to 256 lines. Batches containing a warning, error, lifecycle or diagnostic record are `fsync`ed; other batches are synced at least every 30 s.
- **Survives power cuts:** records are single lines, and a segment whose last byte is not a newline gets one on open, so a torn write stays one garbled line.
- **Clean versus unclean shutdown:** `session.state` holds this session's ID and `RUNNING`, `CLEAN` or `CRASHED`. On the next start the previous value is read back and journaled (`previous_session`, `previous_session_ended_uncleanly`). This separates a low-memory kill or a power cut from a crash or a normal exit. The platform's own exit records add the reason on API 30 and later (`platform_exit_record`).
- **Boot and launch counters, boundary marks:** the Diagnostics tab's "Mark reproduction boundary" writes a labelled line, so an exported bundle can be cut at the moment the driver saw the problem.
- **Record format** (`JournalFormat`): `<local time> +<elapsedRealtime ms> <session id> <pid>/<thread> <I|W|E> <CHANNEL> <event> k=v k="v w" …`. Values are escaped so a value cannot forge a second record, and are clipped at 512 characters.

**Redaction (`Redactor`),** applied to every value and again to every line of an exported bundle: **[Verified by build output]**
- Bluetooth MAC addresses are masked to `XX:XX:XX:XX:ab:cd`.
- `name=`, `btName=`, `devName=`, `phoneName=`, `callName=` and `callNumber=` values are replaced with `<redacted>`.
- USB serial numbers are never written raw. `Redactor.fingerprint` turns them into `sha:` plus 8 hex digits, which is enough to tell two Auto Box units apart but not to recover the serial.

Call data is excluded at the source: `CALL_STATUS` frames carry the caller's name and number, but only the numeric status and direction are read and journaled (`CarlinkManager.kt:3316-3325`). **[Verified by code]**

**Layer 3: Crashlytics.** Journal records become Crashlytics breadcrumbs, so a later non-fatal carries recent context. Keys describe the current state, and non-fatals are rate-limited (§4, row 15). **[Verified by code]**

**Crash capture (`FailureCapture`):** an uncaught exception is journaled as `uncaught_exception`, the session is marked `CRASHED`, the journal is flushed within a 1.5 s budget, and the exception is then passed to the previous handler (Crashlytics). **[Verified by code]**

**Support bundle (`SupportBundle`):** it writes `cacheDir/support/carlink-support-<session>.txt` containing a header, the full diagnostics snapshot, and every journal segment re-scrubbed. It leaves the app only through the system "save as" picker (Storage Access Framework) chosen by the user. It contains the Firebase project and app IDs, which are not secrets; the API key appears only as present or missing. **[Verified by code]**

**Journal events by channel** (the vocabulary used in §8, §9, §11, §13, §22 and §25): **[Verified by code]**

| Channel | Events |
|---|---|
| LIFECYCLE | `process_start`, `previous_session`, `previous_session_ended_uncleanly`, `platform_exit_record`, `uncaught_handler_installed`, `running_as_headless_system_user`, `activity_create`, `activity_start`, `activity_stop`, `activity_new_intent`, `activity_destroy`, `clean_shutdown`, `task_removed`, `media_session_created`, `media_session_released` (§29) |
| SESSION | `state`, `connect_attempt`, `connect_dropped`, `attach_ignored`, `phone_plugged`, `session_error` |
| USB | `attach_broadcast`, `attach_broadcast_other`, `detach_broadcast`, `detach_broadcast_other`, `adapter_found`, `adapter_not_found`, `adapter_open_failed`, `open_failed`, `bus_snapshot`, `detach_handled`, `bulk_read_failed`, `bulk_write_failed`, `read_loop_failed`, `video_processing_failed` |
| USB_AUTH | `attach_intent_delivered`, `platform_usb_routing`, `identity`, `descriptor_drift`, `pre_open_permission`, `permission_request`, `permission_dialog_shown`, `permission_dialog_closed`, `connect_in_headless_system_user` |
| INPUT | `key_event` (window path), `media_button` (media-session path), `key_decision`, `media_transport`, `media_controller_connected`, `media_controller_disconnected`, `media_controller_rejected` (§29) |
| VOICE | `assistant_service_ready`, `assistant_service_shutdown`, `assistant_session_shown`, `siri_button_down`, `siri_button_up`, `siri_tap_rejected`, `siri_started_by_phone` |
| CALL | `call_state`, `call_status_raw`, `call_status_unparsed`, `call_key_with_unknown_call_state`, `session_lost_mid_call` |
| THEME | `host_night_mode`, `night_mode` |
| AUDIO | `voice_mode` |
| ADAPTER | `no_initial_response`, `adapter_silent` (measured gap, §29), `read_device_gone` (§29), `heartbeat_failed`, `header_parse_error`, `send_failed`, `transport_error`, `message_callback_failed`, `message_handler_failed` |
| FIREBASE | `status` |
| DIAG | `crashlytics_proof_recorded`, `test_crash_armed`, `restarted_after_test_crash`, `unsent_reports_check`, `send_unsent_reports`, `support_bundle_built`, `journal_unavailable` |
| ERROR | `uncaught_exception`, `nonfatal_recorded`, `nonfatal_suppressed`, `nonfatal_not_reportable` |

**Main thread.** `record()` does no I/O on the caller's thread. **[Verified by code]** It has not been measured on a head unit. **[Blocked by missing hardware access]**

## 8. Reproduction matrix

None of these scenarios has been run: every row is **[Blocked by missing hardware access]**. The last column is what the journal should show with the current (archive) connection behaviour, §28.

| # | Scenario | How | Expected journal evidence |
|---|---|---|---|
| U1 | First connection | Plug in the Auto Box on a fresh install; tick "Always open"; tap Allow | `permission_request` → `permission_dialog_shown` → `permission_dialog_closed outcome=granted` |
| U2 | Replug, Carlink in front | Unplug, wait 5 s, plug in | `attach_broadcast` → `connect_attempt origin=attach-broadcast` → `permission_request` → `outcome=granted`; or, if the platform granted first, `pre_open_permission hasPermission=true` and no prompt |
| U3 | Replug, Carlink in background | Same, with another app in front | As U2 |
| U4 | Replug after process death | `adb shell am kill com.<OWNERAPPID>.carplayfull` with Carlink in background, then replug | `process_start`, then either `attach_intent_delivered` with no prompt, or `permission_request` |
| U5 | Ignition cycle | Car off until the head unit sleeps, then on | `connect_attempt`, then `pre_open_permission hasPermission=true` or `permission_request` → `outcome=granted` |
| U6 | Head-unit reboot | Reboot with the Auto Box attached | As U5 |
| U7 | Driver denies | Tap Deny | `permission_dialog_closed outcome=denied`; the next attach asks again (expected) |
| U8 | Dialog closed by Home | Press Home while the dialog is up | `outcome=denied`; no Carlink cluster launch while it was up |
| U9 | Removal mid-initialization | Unplug during connect | `detach_handled`, or `outcome=denied` if the dialog was up; no crash; reconnect on replug |
| V1 | Voice short press | CarPlay active, Carlink selected as assistant | `assistant_session_shown keyLaunched=true` → `siri_button_down` → `siri_button_up` → `siri_started_by_phone` |
| V2 | Voice long press | Hold about 1–2 s | As V1 |
| V3 | Voice held press | Hold longer than 3 s | As V1; one Siri request |
| V4 | Voice with no phone | No CarPlay session | `assistant_session_shown` → `siri_tap_rejected` |
| V5 | Voice while Siri is up | Press again | Recorded; CarPlay decides |
| V6 | Baseline, other assistant | GM or Google assistant selected | Reproduces the message; no `assistant_session_shown` |
| C1 | Reject an incoming call | Ringing, press hang-up | `key_event` or `media_button` → `key_decision decision=Forward command=PHONE_HANG_UP delivered=true` → `call_state` to IDLE |
| C2 | End an active call | In call, press hang-up | As C1 |
| C3 | Cancel an outgoing call | Dialing, press hang-up | As C1 |
| C4 | No call | Press the same button | `key_decision decision=PassThrough`; vehicle mute unchanged |
| C5 | Remote party hangs up | Wait for the remote end, then press | `call_state` to IDLE, then PassThrough |
| C6 | CarPlay lost mid-call | Unplug the Auto Box during a call | `session_lost_mid_call`; the next press passes through |
| C7 | Double press | Two presses within 0.6 s during a call | One `Forward`, then `Swallow reason="call command debounced…"` |
| C8 | Answer | Ringing, press the call key | `Forward command=PHONE_ANSWER` |
| C9 | Carlink not in front | Repeat C1 and C2 from the GM home screen | `media_button` → `key_decision path=media_session` |
| N1 | Day/night flip, Carlink in front | Headlights, sensor, or `adb shell cmd uimode night yes` | `host_night_mode source=application` → `night_mode trigger=HOST_CHANGED action=SENT` |
| N2 | Day/night flip, Carlink behind | Same, with Carlink in background | As N1 |
| N3 | Session starts at night | Connect CarPlay after dark | `night_mode trigger=PHONE_SESSION_STARTED action=SENT night=true` |
| D1 | Proof non-fatal | §22 step A3 | `crashlytics_proof_recorded`; event in the console |
| D2 | Forced crash (debug) | §22 step A5 | `test_crash_armed` → `restarted_after_test_crash` |
| D3 | Process killed | `am kill` in background | `previous_session_ended_uncleanly` on the next start |
| D4 | Power cut or reboot | Reboot | Boot count increments; previous session readable |

## 9. USB event timeline

### What AOSP does when the Auto Box attaches

**Standard routing,** used when `config_UsbDeviceConnectionHandling_component` is empty: **[Verified by code]**

| Step | Where (12.1; 14) | What happens | Carlink record |
|---|---|---|---|
| 1 | `UsbHostManager12.java:408`; `UsbHostManager.java:423` | Device enumerated; `deviceAttached()` called | — |
| 2 | `UsbProfileGroupSettingsManager12.java:886-890`; `…Manager.java:892-896` | `USB_DEVICE_ATTACHED` **broadcast** to running receivers, **before any grant** | `USB attach_broadcast` (only when `MainActivity` exists) |
| 3 | `…12.java:892`, `:901`; `…Manager.java:898`, `:907` | `resolveActivity()`; saved default looked up with `mDevicePreferenceMap.get(new DeviceFilter(device))`, keyed on vendor, product, manufacturer, product name and serial (`DeviceFilter.java:79-81`) | — |
| 4a | `…12.java:1018`; `…Manager.java:1025` | Default saved: permission **granted** to the default app, then its activity started with the attach intent | `USB_AUTH attach_intent_delivered` |
| 4b | `SystemUI12_strings.xml:85`; `SystemUI_strings.xml:106` | No default saved: the *confirm* dialog "Open %1$s to handle %2$s?". This is a different dialog from the one reported. | — |

**Fixed handler,** used when car_product sets CarUsbHandler (`car_product_config12.xml:89`; `car_product_config.xml:90-91`): **[Verified by code]**

| Step | Where | What happens |
|---|---|---|
| 1 | `UsbHostManager12.java:243`, `:410`; `UsbHostManager.java:257`, `:425` | `deviceAttachedForFixedHandler()` |
| 2 | `UsbProfileGroupSettingsManager12.java:915-938`; `…Manager.java:921-944` | Broadcast first, then grant to CarUsbHandler, then start its `UsbHostManagementActivity` |
| 3 | `carusb_UsbHostController12.java:164`, `:225-226` | CarUsbHandler reads **its own** settings store, not the platform's saved default. With exactly one matching app it applies the settings without asking. |
| 4 | `carusb_UsbDeviceHandlerResolver12.java:168-170` | `grantPermission(device, uid)`, then `startActivity` |
| 5 | `carusb_AndroidManifest12.xml:55-58` | At boot, `BootUsbScanner` (`LOCKED_BOOT_COMPLETED`) repeats steps 3–4 for devices already attached |

**The dialog in question** is `usb_device_permission_prompt` with the `always_use_device` checkbox (`SystemUI12_strings.xml:76`, `:103`; `SystemUI_strings.xml:85`, `:124`). It is started only by `UsbUserPermissionManager.requestPermission` on an app's behalf (`UsbUserPermissionManager12.java:712-743`, `:541`; `UsbUserPermissionManager.java:716-747`, `:545`). **[Verified by code]**

**When the tick is saved:** **[Verified by code]**
- Android 12: `UsbPermissionActivity.onDestroy()` grants and then calls `setDevicePackage()` only if Allow was tapped and the box was ticked (`UsbPermissionActivity12.java:144-172`, `:185-188`).
- Android 13 and later: `onConfirm()` calls `setDefaultPackage()` (`UsbPermissionActivity14.java:76-81`; `UsbDialogHelper.java:184-188`).
- In both versions the dialog is `finishOnCloseSystemDialogs`, so a Home press or another close-system-dialogs event finishes it with nothing saved (`SystemUI12_AndroidManifest.xml:437-441`; `SystemUI14_AndroidManifest.xml:540-545`).
- A window placed over the dialog does not destroy it, but the driver cannot answer it.

### What Carlink did (the archive)

1. The runtime attach receiver in `MainActivity` (added by the first attempt) called `CarlinkManager.start()` as soon as the broadcast in step 2 arrived. **[Verified by code]**
2. `openWithPermission` → `hasPermission()` was false, because step 4a or 4 had not happened yet → `requestPermission()` → the permission dialog. **[Verified by code]**
3. The request gave up after 30 s: it reported "denied" and reopened the dialog-visible gate while the dialog was still on screen. This behaviour is back in place (§28). **[Verified by code]**

### What Carlink does now

The archive's behaviour, with journaling (§28):

1. The attach broadcast is journaled (`attach_broadcast`) and starts a connect attempt (`connect_attempt origin=attach-broadcast`).
2. Connect attempts are serialized; a second caller arriving mid-connect is dropped (`connect_dropped`).
3. `pre_open_permission hasPermission=false` → Carlink requests permission straight away (`permission_request origin=… handler=… launchedByAttach=… user=…`), one request at a time, re-checking after it acquires the lock.
4. The request waits up to 30 s for an answer. While it is outstanding, `MainActivity` does not launch the cluster activity or bring itself to front (`permission_dialog_shown` … `permission_dialog_closed outcome=granted | denied | timed_out | cancelled`). As in the archive, a dialog still unanswered after 30 s is reported as denied while it stays on screen, and an answer given after that applies to a connect attempt that has already failed.
5. Every connect records the device identity: vendor ID, product ID, manufacturer and product strings, and the serial fingerprint where readable (`identity`). A change since the last run is flagged (`descriptor_drift`).

Steps 1 to 5 are **[Verified by code]**. The identity and drift logic is **[Verified by build output]** (`UsbDeviceIdentityTest`).

## 10. Root cause of the recurring USB prompt

**Established:**
- The recurring dialog is the permission dialog, which exists only because an app requested permission. **[Verified by code]** On this device that app is Carlink, because Carlink is the only app with a filter for the Auto Box that requests access. **[Likely but not yet verified]**
- The per-device grant never outlives the attachment. So "remembering" can only mean the platform re-granting on each attach from the saved association, and an app cannot store or restore that grant itself. **[Verified by code]**

**Why Carlink lacked permission when it asked.** There are five causes. Which of them applied on the owner's head unit cannot be decided without its journal.

| Cause | Mechanism | Evidence | How the journal shows it | App fix |
|---|---|---|---|---|
| (d) Asked before the platform granted | The broadcast precedes the grant on both routing paths (§9), and the archive's attach receiver connected on the broadcast | **[Verified by code]** | `attach_broadcast` → `permission_request`, followed shortly by `attach_intent_delivered` | None now. A bounded wait was tried in build 156 and removed (§28). |
| (c) The platform does not consult the association | A fixed handler (CarUsbHandler) ignores the saved default; it grants on its own, later, and at boot after its rescan | AOSP: **[Verified by code]** | `platform_usb_routing handler=…`; the "Platform USB connection handler" row | None in the app (§17) |
| (c) GM's actual configuration | Whether GM uses CarUsbHandler or its own handler | **[Blocked by missing platform access]** | Same | — |
| (a) Tick never saved | The tick is saved only on Allow. A covered dialog cannot be answered; a close-system-dialogs event finishes it unsaved. | **[Verified by code]** | `permission_dialog_shown` then `permission_dialog_closed outcome=denied` with no Deny tap | Yes: Carlink no longer covers the dialog |
| (b) Descriptor changed | The association is keyed on manufacturer, product and serial; an Auto Box that reports a different serial or strings after power-up is a new device | **[Blocked by missing hardware access]** | `identity`, `descriptor_drift` | None in the app (§17) |
| (e) Wrong Android user | The association was saved, or the grant made, in a different user on a headless-system-user build | **[Blocked by missing hardware access]** | `running_as_headless_system_user`, `connect_in_headless_system_user`, `permission_request user=…` | None in the app (§17) |

**Conclusion.** The prompt recurs because Carlink requested permission before, or instead of, the platform's own grant. Cause (d) is verified in code on both AOSP versions and both routing paths. It was made more likely by the archive's runtime attach receiver, which connected on the broadcast. **[Verified by code]** Whether (d) alone explains the owner's vehicle, or (a), (b), (c) or (e) also apply, is **[Likely but not yet verified]**.

**Status.** The bounded platform-grant wait that earlier revisions of this section presented as the fix for (d) was removed after build 156 (§28). The recurring prompt is therefore not fixed in the app. The journal still records which cause applies, and §17 lists the changes needed outside the app. **[Verified by code]**

## 11. Voice-button event timeline

| Step | Where (12.1; 14) | What happens | Carlink record |
|---|---|---|---|
| 1 | VHAL → `CarInputService` | The wheel key arrives as `KEYCODE_VOICE_ASSIST` and is special-cased; it is **never** injected into the app input pipeline (`CarInputService12.java:355-358`; `CarInputService.java:476-483`) | none |
| 2 | Key down (`CarInputService12.java:506-510`; `:742` onward) | A registered projection key handler gets `KEY_EVENT_VOICE_SEARCH_KEY_DOWN` | none |
| 3 | Short press, key up (`CarInputService12.java:520-525`; `:742-763`) | A projection handler subscribed to `…SHORT_PRESS_KEY_UP` takes it and nothing else runs; otherwise `launchDefaultVoiceAssistantHandler()` | — |
| 4 | Long press (`CarInputService12.java:529-541`; `:765-777`) | Order: projection handler, then Bluetooth voice recognition, then the default assistant. Bluetooth voice recognition needs `enableLongPressBluetoothVoiceRecognition` and a connected hands-free device (`CarInputService12.java:642-672`); this setup never pairs the phone to the head unit. | — |
| 5 | `CarInputService12.java:675-687`; `CarInputService.java:949-952` and `AssistUtilsHelper.java:115-136` | With no assistant component, it logs and does nothing. Otherwise it calls `showSessionForActiveService(args{EXTRA_CAR_PUSH_TO_TALK=true}, SHOW_SOURCE_PUSH_TO_TALK)` on the active voice interaction service. | — |
| 6 | Carlink, if it is the selected assistant | `CarlinkVoiceInteractionSession.onShow` reads the flags and push-to-talk extra, calls `VoiceAssistBridge.requestSiri`, then hides | `VOICE assistant_session_shown source=… flags=… keyLaunched=… latencyMs=… projectionActive=… siriDelivered=…` |
| 7 | `CarlinkManager.invokeSiriTap` | Rejected when no phone is projecting; otherwise sends `SIRI` (5), and 120 ms later `SIRI_BUTTON_UP` (6), to the Auto Box | `siri_tap_rejected`, or `siri_button_down` then `siri_button_up` |
| 8 | Phone → Auto Box → Carlink | The phone starts Siri and the adapter asks for microphone audio | `siri_started_by_phone` |

Steps 1–7 are **[Verified by code]**, and the voice show-flag decoding is **[Verified by build output]** (`VoiceShowFlagsTest`). Step 8 depends on the phone and the Auto Box. **[Blocked by missing hardware access]**

Short, long and held presses all end in the same single Siri request when Carlink is the assistant, because steps 3–5 open the session once per press. **[Verified by code]** On the vehicle this is still to be confirmed. **[Blocked by missing hardware access]**

## 12. Root cause of the Siri failure

1. **No app can receive the voice key through a window.** `CarInputService` consumes it before app dispatch. An `onKeyDown` or `dispatchKeyEvent` approach, as proposed in earlier notes, cannot work. **[Verified by code]**
2. **Two AOSP owners of the key:** a registered projection key handler, which takes precedence, and the default digital assistant. **[Verified by code]**
3. **"Connect a Phone to Use its Feature" is not an AOSP string** in the sources examined. It matches a GM phone-projection or assistant component reacting to "no phone connected", which is true, because the iPhone is connected to the Auto Box rather than to the head unit. Which GM component shows it is unknown. **[Blocked by missing platform access]**
4. **If the owner is the default assistant** (a GM or Google assistant), selecting "Carlink (Siri via CarPlay)" as the digital assistant sends short presses, and long presses, to Carlink. **[Likely but not yet verified]**
5. **If the owner is a GM projection key handler,** that handler sees the key first and no app setting can change it. `dumpsys car_service --services CarProjectionService` lists registered handlers and their events on Android 14 (`CarProjectionService.java:871-876`, `:995`); the Android 12.1 dump format was not checked. **[Blocked by missing platform access]**
6. **Android does not let an app make itself the assistant.** The driver has to choose it in Settings, and Carlink does not try to automate that choice. **[Likely but not yet verified]**

Changes in this change set: the session records how it was launched (flags, push-to-talk, latency, whether a phone was projecting, whether the Siri request was delivered); the Siri press is journaled at each step; the Diagnostics tab shows whether Carlink holds the assistant role and is the active voice interaction service; README corrected (§15). No change to the local Android assistant, and no attempt to use it for Siri.

## 13. Hang-up-button event timeline

| Step | Where (12.1; 14) | What happens |
|---|---|---|
| 1 | VHAL → `CarInputService` | `KEYCODE_CALL` is special-cased (step 5). Every other key goes to privileged capture clients first (`CarInputService12.java:372`; `CarInputService.java:495`), then into the normal input pipeline. |
| 2a | `KEYCODE_ENDCALL` (`PhoneWindowManager12.java:3603-3617`; `PhoneWindowManager.java:4199-4205`) | `ACTION_PASS_TO_USER` is cleared, so no app sees it, and `TelecomManager.endCall()` is called. With no Telecom call this returns false and the end-call long-press behaviour is armed. |
| 2b | `KEYCODE_MUTE`, Android 12 (`PhoneWindowManager12.java:3706-3717`) | Media-key group: delivered to the focused window. If the window does not handle it, or a global-priority session is active, it goes to the active media session. |
| 2c | `KEYCODE_MUTE`, Android 14 (`PhoneWindowManager.java:4302-4305`) | Consumed; toggles microphone mute. |
| 2d | `KEYCODE_HEADSETHOOK` (`PhoneWindowManager12.java:3709`) | Same media-key group as 2b |
| 3 | Carlink window path (`MainActivity.dispatchKeyEvent`) | Every key reaching the window is journaled (`INPUT key_event key=… code=… phase=… scan=… source=… device=… heldMs=… mapped=…`), then mapped keys go to `CarlinkManager.routeVehicleKey(path="window")` |
| 4 | Carlink media-session path (`MediaSessionManager.onMediaButtonEvent`) | Journaled (`INPUT media_button key=… phase=… from=…`), then offered to `routeVehicleKey(path="media_session")`. If not consumed, the default Media3 handling (play, pause, next, previous) runs as before. |
| 5 | `KEYCODE_CALL` (`CarInputService12.java:543-573`; `CarInputService.java:779-826`) | Accept a ringing Telecom call, else end a Telecom call if configured, else the projection handler, else the dialer. Never delivered to an app. |
| 6 | `VehicleKeyRouter` | The decision comes from the CarPlay call state (below) |
| 7 | Auto Box | `PHONE_ANSWER` (300) or `PHONE_HANG_UP` (301). There is no separate reject command: hang-up while ringing rejects. |
| 8 | Acknowledgement | The next `CALL_STATUS` frame from the phone (`CALL call_status_raw`, `call_state`) |

Steps 1–5 and 7 are **[Verified by code]**; step 6 is **[Verified by build output]**; step 8 on the vehicle is **[Blocked by missing hardware access]**.

**Call-state source:** the adapter's iAP2 `CALL_STATUS` frames (MediaData subtype 100), with the adapter's phone-call audio commands as a fallback ringing signal (`CallStateTracker.Source` = `CALL_STATUS` or `AUDIO_COMMAND`). The state is never inferred from the screen, and nothing is registered with Telecom. **[Verified by code]**

**Router policy (`VehicleKeyRouter`):** **[Verified by build output]**

| Key intent | Ringing (incoming) | Dialing | Active | Idle / disconnecting | Unknown |
|---|---|---|---|---|---|
| End call (`ENDCALL`) | Reject (`PHONE_HANG_UP`) | Cancel (`PHONE_HANG_UP`) | Hang up (`PHONE_HANG_UP`) | Pass through | Pass through, warning `call_key_with_unknown_call_state` |
| Accept (`CALL`) | Answer (`PHONE_ANSWER`) | Pass through | Pass through | Pass through | Pass through |
| Hook toggle (`HEADSETHOOK`) | Answer | Hang up | Hang up | Pass through (play/pause) | Pass through |
| Any key with no CarPlay session | Pass through | | | | |

Further rules:
- One press gives one action: auto-repeats of a consumed key are swallowed, and a second call command within 600 ms is debounced.
- A key-up always follows its key-down's decision.
- Call state and key-router state are both cleared on every session end (`resetInputAndCallState`).

## 14. Root cause of the call-control failure

1. **`KEYCODE_ENDCALL` is Telecom-only.** The window manager consumes it and calls `TelecomManager.endCall()`. A CarPlay call carried by the Auto Box is not a Telecom call, so the press ends nothing. **[Verified by code]**
2. **"It only mutes"** fits either path. The button may send `KEYCODE_MUTE`, which is mic mute on Android 14 and a media key on Android 12, or GM's own layer may map the button to mute before Android sees it. Which one happens is unknown. **[Blocked by missing hardware access]**
3. **The archive already had the router** (from the first attempt), but only on the window path. Android sends media keys to the media session whenever Carlink is not the focused window, and there the archive's `onMediaButtonEvent` only observed the key and applied the default play/pause. This change set routes that path through the same policy. **[Verified by code]** The router logic, including a press seen by both paths, is **[Verified by build output]**.
4. **`KEYCODE_MUTE` is deliberately not mapped to hang-up.** On Android 12 it can reach Carlink, but mapping it would turn a driver's in-call mute into a hang-up if the vehicle uses the same key for mute. That needs vehicle evidence first: a `key_event` or `media_button` record with `KEYCODE_MUTE` for the hang-up button, and a separate key for mute. **[Likely but not yet verified]**
5. **If the button produces `ENDCALL`,** or anything consumed before app dispatch, no app-level fix exists. See §17. **[Requires vendor or firmware support]**

## 15. Application changes implemented

**Diagnostics (all new).** **[Verified by build output]**
- `CarlinkApplication`, and a `Diagnostics` bootstrap.
- `DiagnosticSession`: the session ID.
- `DiagnosticJournal`: layer 2.
- `JournalFormat` and `Redactor`.
- `CrashReporter`: layer 3, the proof, forced crash, and unsent reports.
- `NonFatalRateLimiter`.
- `FailureCapture`.
- `ProcessExitHistory`.
- `FirebaseReachability`.
- `DiagnosticsSnapshot` and `LiveDiagnostics`.
- `SupportBundle`.

**Logger.** Error forwarding to Crashlytics no longer depends on the verbosity preset; INFO and higher on non-noisy tags become breadcrumbs. **[Verified by build output]**

**USB.** **[Verified by build output]**
- `UsbPlatformInfo`: reads the configured connection-handler component, for the journal and the Diagnostics screen.
- Connect attempts carry an origin (for example `surface-ready` from `MainScreen`, or the attach broadcast) and are journaled (`connect_attempt`, `connect_dropped`).
- Journaling of origin, handler, user and outcome for every permission request.
- Descriptor-drift checks.
- Corrected comments about how and when SystemUI saves the tick.
- Kept from the first attempt: one permission request at a time with a re-check after acquiring the lock, the 30 s timeout, the package-scoped `PendingIntent` (mutable only on Android 12 and later, where the system fills in the extras) with a non-exported receiver, identity recording, the launched-by-attach flag, the dialog-visible deferral in `MainActivity`, and connect serialization.
- Removed after build 156 (§28): the platform-grant wait (`UsbAuthorization.awaitPlatformGrant`), the rewritten request without the 30 s timeout (`PermissionOutcome`), the replay of attaches that arrived mid-connect, and the post-grant serial check.
- Added after the outside research (§29): `CarlinkManager.connect` runs the first connection attempt on the manager's scope, and the read loop measures adapter silence on a monotonic clock.

**Input and calls.** **[Verified by code]**
- `MainActivity.dispatchKeyEvent` journals every key reaching the window.
- `MediaSessionManager.onMediaButtonEvent` journals media keys and now offers them to `MediaControlCallback.onMediaButtonKey`. `CarlinkManager` routes mapped keys through `routeVehicleKey(path="media_session")`.
- `key_decision` records include the path, the call state and its source, the decision, the reason, and whether the command was delivered.
- Added in §29: `CarlinkMediaBrowserService.onTaskRemoved` keeps the service, and so the media session, when the cluster task is removed. `MediaSessionManager` journals the GM and AAOS media services that connect to the session.

**Voice.** **[Verified by build output]**
- Session journaling and the `VoiceShowFlags` decoder.
- Service ready and shutdown records.
- Siri press journaling in `CarlinkManager`.

**Day/night.** Covered in §25. **[Verified by build output]**

**UI.** **[Verified by code]**
- A Diagnostics tab in Settings, in every build:
  - Firebase status rows;
  - the Firebase endpoint probe;
  - "Mark reproduction boundary";
  - "Export support bundle";
  - snapshot sections: runtime, Firebase, USB, voice, input and calls, day/night, history;
  - the last 60 journal lines.
- The "Crashlytics proof (debug build)" card exists only when `BuildConfig.DEBUG` is true.
- The Logs tab's section card (`LoggingControlCard`) is now shared with the Diagnostics tab. The Logs tab itself still appears only in non-debug builds, as before.

**Adapter transport.** `AdapterDriver` journals transport, heartbeat, parse and send failures under `ADAPTER`. **[Verified by build output]**

**Documents.** Correction banners were added to `startup_input_theme_hud_analysis.md` and `usb_voice_call_integration.md`: their USB-dialog and day/night explanations were partly wrong (see those banners). README voice, hang-up and USB notes were corrected to match this report.

## 16. Manifest and resource changes

| Change | Where | Why |
|---|---|---|
| `android:name=".CarlinkApplication"` | `AndroidManifest.xml:79` | Diagnostics must start before any component |
| `INTERNET`, `ACCESS_NETWORK_STATE` declared explicitly | `AndroidManifest.xml:16-19` | Crashlytics upload and the endpoint probe; the libraries merge them anyway |
| `<queries>` for `com.google.android.gms` and `android.car.usb.handler` | `AndroidManifest.xml:70-76` | Package visibility for the Diagnostics rows (Play services, CarUsbHandler) |
| R8 keep rules for enum names written to the journal (`DiagnosticJournal$Channel`, `$Severity`, `CrashReporter$State`, `CallState`, `CallDirection`, `CallStateTracker$Source`, `CarlinkManager$VoiceMode`, `NightModeSync$Trigger`, `$Action`); `-keepnames` for `VehicleKeyRouter$KeyDecision` subclasses; source-file and line-number attributes; `Throwable` class names | `proguard-rules.pro:115-158` | Release journals and Crashlytics reports stay readable. Not exercised by an R8 build here. |

No permission beyond those two, no new string resources, and no change to the USB device filter or to the voice interaction declarations. The latter came from the first attempt and were reviewed. All of this is **[Verified by code]**.

## 17. Platform, privileged, HAL, vendor, or firmware changes required

These are needed only if the vehicle evidence in §22 shows the matching failure. None can be done by a side-loaded app within Android's permission model.

| Need | Why the app cannot do it | Required change | Owner | Evidence |
|---|---|---|---|---|
| USB association honoured on a fixed-handler build that never grants | CarUsbHandler keeps its own settings and ignores the platform's saved default (§9) | Configure CarUsbHandler's default for the Auto Box's vendor and product IDs, or remove the fixed-handler overlay. Alternatively, preinstall Carlink as a privileged app holding `MANAGE_USB`, so it can use the system USB-management API. | GM or head-unit integrator | **[Requires vendor or firmware support]** |
| Stable device identity | The association is keyed on manufacturer, product and serial; an Auto Box whose serial or strings change per boot is a new device each time | A fixed serial and strings in the Auto Box firmware | Auto Box vendor | **[Requires vendor or firmware support]** |
| Grant in the right user on headless-system-user builds | The grant and the saved default are per user | Platform grants to the foreground user | GM | **[Requires vendor or firmware support]** |
| Voice key to Carlink despite a GM projection handler | Registering a projection key handler needs `android.car.permission.CAR_PROJECTION`, which is `signature|privileged` (`CarService12_AndroidManifest.xml:192`; 14: `:252`) | GM stops registering its handler when its own phone projection is idle, or grants Carlink the privilege | GM | **[Requires vendor or firmware support]** |
| Hang-up key when it is `ENDCALL`, or `MUTE` on Android 14 | Consumed before app dispatch; capturing it needs `CAR_MONITOR_INPUT` (`signature|privileged`, `CarService12_AndroidManifest.xml:872`; 14: `:909`) | Vendor key remap to a key apps receive during non-Telecom calls, or a privileged capture | GM | **[Requires vendor or firmware support]** |
| Call key (`KEYCODE_CALL`) | Consumed by `CarInputService`; the projection route needs `CAR_PROJECTION` | As above | GM | **[Requires vendor or firmware support]** |
| Day/night when the vehicle never updates Android's UI mode | Carlink follows `Configuration.uiMode` | Either GM publishes night mode through `UiModeManager`, or Carlink adds the VHAL `NIGHT_MODE` fallback (§25). The fallback needs only `CAR_EXTERIOR_ENVIRONMENT`, which is a normal permission (`CarService12_AndroidManifest.xml:244`; 14: `:305`), so it is an app change, not a vendor one. | Carlink (fallback) or GM | **[Likely but not yet verified]** |
| Telecom-level control of CarPlay calls | The call is not a Telecom call, and registering a fake one is forbidden and would misrepresent the call | None; not an option | — | **[Verified by code]** |

## 18. Files changed

48 files: 47 code and document files, plus this report. "New" means created by this change set; "Modified" means the file existed in the archive.

**New (24):**
- `app/src/main/kotlin/com/carlink/CarlinkApplication.kt`
- `app/src/main/kotlin/com/carlink/diagnostics/`: `CrashReporter.kt`, `DiagnosticJournal.kt`, `Diagnostics.kt`, `DiagnosticSession.kt`, `DiagnosticsSnapshot.kt`, `FailureCapture.kt`, `FirebaseReachability.kt`, `JournalFormat.kt`, `LiveDiagnostics.kt`, `NonFatalRateLimiter.kt`, `ProcessExitHistory.kt`, `Redactor.kt`, `SupportBundle.kt`
- `app/src/main/kotlin/com/carlink/platform/NightModeSync.kt`
- `app/src/main/kotlin/com/carlink/ui/settings/DiagnosticsTab.kt`
- `app/src/main/kotlin/com/carlink/usb/UsbPlatformInfo.kt`
- `app/src/main/kotlin/com/carlink/voice/VoiceShowFlags.kt`
- Tests: `diagnostics/JournalFormatTest.kt`, `diagnostics/NonFatalRateLimiterTest.kt`, `diagnostics/RedactorTest.kt`, `platform/NightModeSyncTest.kt`, `voice/VoiceShowFlagsTest.kt`
- `documents/reference/diagnostics_usb_voice_call_theme_report.md` (this report)

**Modified (24):**
- `app/proguard-rules.pro`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/kotlin/com/carlink/`:
  - `CarlinkManager.kt`
  - `MainActivity.kt`
  - `input/SteeringWheelKeyMapper.kt`
  - `input/VehicleKeyRouter.kt`
  - `logging/Logger.kt`
  - `media/CarlinkMediaBrowserService.kt` (§29)
  - `media/MediaSessionManager.kt`
  - `protocol/AdapterDriver.kt`
  - `ui/MainScreen.kt`
  - `ui/SettingsScreen.kt`
  - `ui/settings/LogsTab.kt`
  - `ui/settings/SettingsTab.kt`
  - `usb/UsbAuthorization.kt`
  - `usb/UsbDeviceIdentity.kt`
  - `usb/UsbDeviceWrapper.kt`
  - `voice/CarlinkVoiceInteractionService.kt`
  - `voice/CarlinkVoiceInteractionSession.kt`
- Tests: `input/VehicleKeyRouterTest.kt`, `usb/UsbDeviceIdentityTest.kt`
- `README.md`
- `documents/reference/startup_input_theme_hud_analysis.md`
- `documents/reference/usb_voice_call_integration.md`

The list comes from file timestamps against the archive extraction, because the archive has no git history. **[Verified by code]**

## 19. Tests added or updated

| Test class | Tests | New or updated | Covers |
|---|---|---|---|
| `JournalFormatTest` | 9 | New | Escaping, quoting, clipping, forged-record prevention, throwable rendering |
| `NonFatalRateLimiterTest` | 3 | New | Per-process cap, per-key interval |
| `RedactorTest` | 6 | New | MAC masking and boundaries, name-style values, serial fingerprints |
| `NightModeSyncTest` | 10 | New | Primer, phone-session re-send, dedupe, failed-write retry, session reset |
| `VoiceShowFlagsTest` | 3 | New | Show-flag decoding |
| `VehicleKeyRouterTest` | 25 | Updated | Every call, voice and pass-through rule, debounce, reset; the same press routed by both the window and the media session |
| `UsbDeviceIdentityTest` | 10 | Updated | Identity comparison and drift fields |
| `SteeringWheelKeyMapperTest` | 6 | Unchanged | Key mapping |
| `CallStateTrackerTest` | 17 | Unchanged | Call-state transitions and sources |

**Result:** 89 passed, 0 failed (`BUILD SUCCESSFUL`, Gradle 9.4.0, JDK 17). **[Verified by build output]**

**Harnesses.** The Android Gradle build could not run, because no Android SDK was available and installing one would have accepted its licence on the owner's behalf. Off-repo Gradle projects in the system temp directory were used instead. **[Verified by build output]**
- `%TEMP%\carlink-verify` compiles the Android-free sources in place, with minimal stubs for `KeyEvent` and similar types, and runs the repository's own `app/src/test` suite against them.
- `%TEMP%\carlink-compile` compiles these sources against the real Android API 35 (Robolectric android-all 15) plus the Firebase and AndroidX jars: `CarlinkApplication`, `diagnostics/**`, `logging/Logger.kt`, `usb/**`, `protocol/**`, `audio/AudioFormats.kt`, `input/VoiceAssistBridge.kt`, `voice/**` and `platform/NightModeSync.kt`, 125 classes in all after the §28 revert. Result: `BUILD SUCCESSFUL`, 0 compiler warnings or errors.
- A copy of that project also compiles `CarlinkManager.kt`, `input/**` and `phone/**`. It reports 120 errors, all in `CarlinkManager`. Each one is on a line that references the audio, GNSS, media, navigation, platform-detection, settings, util or video packages, whose AndroidX dependencies are not available here, or is a knock-on of such a reference. None falls on a line that uses the diagnostics, call-state, key-routing, day/night or touch code, so those parts of `CarlinkManager` type-check. Whether its callback override matches `MediaSessionManager.MediaControlCallback` cannot be checked this way, because the two files are not compiled together.
- `%TEMP%\carlink-compile-media` (added in §29) compiles the media package (`MediaSessionManager`, `CarlinkMediaBrowserService`, `UsbAdapterPlayer`, `AlbumArtCache`) with the first harness's sources. It uses Media3 1.10.0 from Google Maven, Guava 33.3.1-android and lifecycle 2.5.1, with stubs for `R`, `MainActivity` and the Java `LogCallback`. The only errors are two in `CarlinkMediaBrowserService` on unchanged notification-channel lines, caused by the strict nullability annotations in the harness's framework jar. The pre-change file shows the same two.

**Not built or tested:**
- `MainActivity.kt`, and the parts of `CarlinkManager.kt` that call the packages listed above;
- the Compose UI files (`DiagnosticsTab`, `SettingsTab`, `LogsTab`, `SettingsScreen`, `MainScreen`);
- the merged manifest, R8 and lint;
- anything needing a device: journal file I/O, Crashlytics, USB, input, audio.

## 20. ADB commands used

**No ADB command was executed.** No device was connected, and the Phase 2.3 commands below are documented, not run. There is therefore no output to show. **[Blocked by missing hardware access]**

Crashlytics and Firebase (Phase 2.3):

```sh
adb shell setprop log.tag.FirebaseCrashlytics DEBUG
adb logcat -c
adb logcat -v threadtime FirebaseCrashlytics:D FirebaseApp:D FirebaseInitProvider:D GoogleServices:D AndroidRuntime:E *:S
adb logcat -v threadtime
```

In that output, look for:
- the Crashlytics initialization line and the SDK version;
- whether automatic data collection is reported enabled;
- missing `google_app_id` or resource errors;
- report enqueue and upload lines, and HTTP status codes;
- DNS, TLS or `UnknownHostException` failures;
- `AndroidRuntime` fatal exceptions;
- process death (`ActivityManager: Killing … com.<OWNERAPPID>.carplayfull`).

Exact wording varies by SDK version.

Carlink's own layer-1 tags:

```sh
adb logcat -v threadtime CL.LIFECYCLE:V CL.SESSION:V CL.USB:V CL.USB_AUTH:V CL.INPUT:V CL.VOICE:V CL.CALL:V CL.AUDIO:V CL.ADAPTER:V CL.THEME:V CL.FIREBASE:V CL.DIAG:V CL.ERROR:V *:S
```

The journal itself. `run-as` works on debug builds only; for release builds, use Settings → Diagnostics → Export support bundle.

```sh
adb exec-out run-as com.<OWNERAPPID>.carplayfull ls -l files/diagnostics
adb exec-out run-as com.<OWNERAPPID>.carplayfull cat files/diagnostics/session.state
adb exec-out run-as com.<OWNERAPPID>.carplayfull sh -c 'cat files/diagnostics/journal.*.log' > carlink-journal.txt
```

Platform state:

| Command | Answers |
|---|---|
| `adb shell getprop ro.build.version.sdk` and `adb shell getprop ro.build.fingerprint` | Android 12 or 14, and which GM build (do not publish the fingerprint's serial-like parts) |
| `adb shell dumpsys user` | Headless-system-user mode and the current user |
| `adb shell dumpsys usb` | Attached devices, the connection-handler component, and saved per-device defaults |
| `adb shell dumpsys car_service --services CarInputService` | Input service configuration, such as the long-press delay and "call button ends ongoing call" |
| `adb shell dumpsys car_service --services CarProjectionService` | Whether a projection key handler is registered, and for which events |
| `adb shell dumpsys voiceinteraction` | The active voice interaction service |
| `adb shell dumpsys role` | Holder of `android.app.role.ASSISTANT` |
| `adb shell settings get secure voice_interaction_service` | The same, from settings |
| `adb shell dumpsys uimode` | Night mode, car mode, and whether night mode is being set |
| `adb shell dumpsys car_service --services CarNightService` | Whether the display follows the sensor ("Forced Mode?") |
| `adb shell cmd car_service get-property-value 0x11200407` | The VHAL `NIGHT_MODE` property |
| `adb shell dumpsys activity processes` | Carlink's process state (cached or foreground) |
| `adb shell pm dump com.<OWNERAPPID>.carplayfull` | Installed version, flags, permissions |

Stimuli for validation:

| Command | Purpose |
|---|---|
| `adb shell cmd uimode night yes` / `no` / `auto` | Flip Android's night mode without waiting for dusk |
| `adb shell cmd car_service day-night-mode day` / `night` / `sensor` | Force the car's day/night mode, or return it to the sensor |
| `adb shell am kill com.<OWNERAPPID>.carplayfull` (with Carlink in background) | Simulate a low-memory kill |
| `adb reboot` | Head-unit reboot |

`am force-stop` is avoided on purpose: it puts the app into the stopped state, which is not a situation the vehicle produces.

## 21. Sanitized evidence

**No device logs exist for this investigation.** The evidence below is build output and source code only.

Build output, final run on 2026-09-22 (excerpt):

```text
VehicleKeyRouterTest > a hook press seen by both the window and the media session is decided the same way twice PASSED
NightModeSyncTest > a failed phone-session write is retried by the next identical host value PASSED
> Task :test
BUILD SUCCESSFUL in 19s
(89 tests: CallStateTrackerTest 17, JournalFormatTest 9, NightModeSyncTest 10, NonFatalRateLimiterTest 3,
 RedactorTest 6, SteeringWheelKeyMapperTest 6, UsbDeviceIdentityTest 10, VehicleKeyRouterTest 25, VoiceShowFlagsTest 3)

> Task :compileKotlin
BUILD SUCCESSFUL in 19s
(real-API compile harness, 0 compiler diagnostics)
```

AOSP 12.1: the attach broadcast goes out before any grant (`UsbProfileGroupSettingsManager12.java:886-893`):

```java
public void deviceAttached(UsbDevice device) {
    final Intent intent = createDeviceAttachedIntent(device);

    // Send broadcast to running activities with registered intent
    mContext.sendBroadcastAsUser(intent, UserHandle.ALL);

    resolveActivity(intent, device, true /* showMtpNotification */);
}
```

AOSP 12.1: the tick is saved only after Allow, from `onDestroy` (`UsbPermissionActivity12.java:153-158`):

```java
if (mPermissionGranted) {
    service.grantDevicePermission(mDevice, mUid);
    if (mAlwaysUse != null && mAlwaysUse.isChecked()) {
        final int userId = UserHandle.getUserId(mUid);
        service.setDevicePackage(mDevice, mPackageName, userId);
    }
}
```

AOSP 12.1: `ENDCALL` is consumed and sent to Telecom (`PhoneWindowManager12.java:3603-3610`):

```java
case KeyEvent.KEYCODE_ENDCALL: {
    result &= ~ACTION_PASS_TO_USER;
    if (down) {
        TelecomManager telecomManager = getTelecommService();
        boolean hungUp = false;
        if (telecomManager != null) {
            hungUp = telecomManager.endCall();
        }
```

AOSP 12.1: the car's night sensor reaches Android's UI mode only in sensor mode (`CarNightService12.java:113-114`):

```java
if (mUiModeManager != null && (mForcedMode == FORCED_SENSOR_MODE)) {
    mUiModeManager.setNightMode(mNightSetting);
```

Illustrative journal records. These show the format only; the values are **synthetic, not observed**.

```text
2026-09-22 19:40:01.123 +84213 DS-20260922-194000-a1b2 4242/main W USB_AUTH permission_request origin=attach-broadcast handler=android.car.usb.handler/.UsbHostManagementActivity launchedByAttach=false user=10
2026-09-22 19:40:03.874 +86964 DS-20260922-194000-a1b2 4242/main I USB_AUTH permission_dialog_closed outcome=granted openMs=2751
2026-09-22 19:52:10.400 +813490 DS-20260922-194000-a1b2 4242/main I INPUT key_decision key=KEYCODE_HEADSETHOOK path=media_session call=ACTIVE/INCOMING/CALL_STATUS decision=Forward command=PHONE_HANG_UP delivered=true
```

## 22. Manual vehicle-validation checklist

### Gate status today

| Phase 9 gate | Status |
|---|---|
| Crashlytics: correct app and package, collection status, controlled non-fatal and fatal visible, session ID visible, upload path proven | Not met; tools in place (§6). **[Blocked by missing hardware access]** |
| Local diagnostics: survives death and restart, bounded, export, redaction, previous session, main thread not blocked | Implemented; format and redaction tested; runtime not observed. **[Blocked by missing hardware access]** |
| USB: enumeration, permission checks and request origin captured; duplicates eliminated; identity changes understood; restarts tested; denial and removal handled; app versus platform limits documented | Captured and documented in code; restart scenarios not run. **[Blocked by missing hardware access]** |
| Voice: physical path, received key, consumption point, CarPlay command and transmission captured; short, long and held presses; success, rejection, timeout, disconnect | Captured in code; not run. **[Blocked by missing hardware access]** |
| Call control: physical event and call-state source captured; hang-up and rejection; no-call mute preserved; remote end, mid-call disconnect, duplicates | Policy unit-tested; not run. **[Blocked by missing hardware access]** |

### Preparation

1. Build the `sideloadDebug` variant with the `google-services.json` for the Firebase project you watch (§24, step 1). Install it over the existing app with the same signing key, so data and the USB association are kept.
2. Keep ADB available if the head unit allows it. Otherwise everything below can be read in Settings → Diagnostics, and exported.
3. On the phone, set CarPlay's Appearance to Automatic (needed for step E).
4. On the head unit, open Settings → Apps → Default apps → Digital assistant app → **Carlink (Siri via CarPlay)**. GM's wording may differ.

### A. Diagnostics and Crashlytics

- **A1.** Open Carlink → Settings → Diagnostics.
  - Pass: package `com.<OWNERAPPID>.carplayfull`; version `1.0.0 (155)`; build type `debug`; Crashlytics state `READY`; collection enabled `true`; Firebase project ID equal to the console project.
- **A2.** With the head unit online, tap Probe Firebase endpoints.
  - Pass: all four endpoints resolve, connect over TLS, and answer.
- **A3.** Tap Record proof non-fatal and note the proof ID (`DS-…-P1`). Fully restart Carlink (reboot the head unit if nothing else ends the process) with the network up. In the Firebase console, open Crashlytics → Non-fatals and search the user ID for the diagnostic session ID.
  - Pass: the event is present, `diag_proof_id` equals the proof ID, and the version and package match A1.
- **A4.** Tap Check unsent reports, then Send unsent reports, and write down both messages.
- **A5.** Tap Force test crash and confirm. Relaunch.
  - Pass: `restarted_after_test_crash` appears in the journal tail, and after upload the crash appears in the console under the session ID.
- **A6.** With Carlink in background, run `adb shell am kill com.<OWNERAPPID>.carplayfull`, or power-cycle the head unit. Relaunch.
  - Pass: "Previous session" shows the earlier session ID, with state `RUNNING`/unclean for a kill or power loss, `CRASHED` after A5, and `CLEAN` after a normal exit.
- **A7.** Tap Export support bundle and save it. On a computer, check for:
  - no complete MAC address;
  - no phone name;
  - serials only as `sha:` tokens;
  - no caller names or numbers.
- **A8.** Check the bundle header or `run-as … ls -l files/diagnostics`.
  - Pass: no journal file larger than 256 KB, and at most four of them.

### B. USB

Before starting, note the Diagnostics USB rows, especially "Platform USB connection handler", and if possible save `adb shell dumpsys usb`.

With the archive's connection behaviour back in place (§28), a prompt on each connection is expected; the checks below are about connecting reliably and recording which cause in §10 applies.

- **B1.** First connection only (fresh install): plug in the Auto Box, tick Always open, tap Allow.
  - Pass: `permission_dialog_closed outcome=granted`, then the session comes up.
- **B2.** Replug with Carlink in front.
  - Pass: at most one dialog, and it stays up until answered; after Allow the session comes up.
  - Journal: `attach_broadcast` → `connect_attempt` → `permission_request` → `outcome=granted`, or `pre_open_permission hasPermission=true` with no prompt.
- **B3.** Replug with Carlink in background. Pass as B2.
- **B4.** Replug after `am kill`. Pass as B2.
- **B5.** Ignition off until the head unit sleeps, then on. Pass as B2.
- **B6.** Reboot the head unit with the Auto Box attached. Pass as B2.
- **B7.** Tap Deny.
  - Expected: `outcome=denied`, the status "USB permission denied", and a new prompt on the next attach.
- **B8.** With the dialog up, press Home.
  - Expected: `outcome=denied`, and no Carlink cluster launch while the dialog was up.
- **B9.** Unplug during connection.
  - Pass: `detach_handled`, no crash, and a normal connection on replug.
- **Whenever a dialog appears unexpectedly:** tap Mark reproduction boundary, then Export support bundle.

### C. Voice

- **C0.** Check the Diagnostics Voice rows.
  - Pass: "Carlink holds assistant role" = `true` and "Carlink is the active VoiceInteractionService" = `true`.
- **C1.** Short press during CarPlay.
  - Pass: Siri starts on the phone, and the journal shows `assistant_session_shown keyLaunched=true` → `siri_button_down` → `siri_button_up` → `siri_started_by_phone`.
- **C2.** Long press (about 1–2 s). Pass as C1.
- **C3.** Held press, over 3 s. Pass as C1, with one Siri request.
- **C4.** Press with no phone connected.
  - Expected: `siri_tap_rejected` and no error screen from Carlink.
- **C5.** Press while Siri is already listening, then disconnect CarPlay mid-Siri. Record what happens.
- **If a press produces no `assistant_session_shown`,** the key did not reach Carlink. Save `dumpsys car_service --services CarProjectionService` and `dumpsys voiceinteraction`, then export the bundle. This is the platform boundary in §12 and §17.

### D. Call control

- **D1.** Incoming call, press hang-up.
  - Pass: rejected; `key_decision decision=Forward command=PHONE_HANG_UP delivered=true`, then `call_state` to IDLE.
- **D2.** Active call, press hang-up. Pass: ended.
- **D3.** Outgoing call still dialing, press hang-up. Pass: cancelled.
- **D4.** No call, press the same button.
  - Pass: the vehicle's mute works as before; `decision=PassThrough`.
- **D5.** Let the remote party hang up, then press. Pass: pass-through.
- **D6.** Unplug the Auto Box during a call.
  - Pass: `session_lost_mid_call`, and the next press passes through.
- **D7.** Double-press quickly during a call. Pass: one command, one "debounced".
- **D8.** Ringing call, press the green call key. Pass: answered.
- **D9.** Repeat D1 and D2 with the GM home screen in front.
  - Pass: `media_button`, then `key_decision path=media_session` with the same result.
- **If D1–D3 leave no `key_event` or `media_button` record at all,** the button never reaches Carlink (§14, §17). Note which key, if any, the journal shows for that button: that record is what decides the `KEYCODE_MUTE` question in §14.

### E. Day/night

- **E1.** Watch the Diagnostics Day/night row "Configuration night flag (process)" while the vehicle display changes between day and night (headlights, dusk, or `adb shell cmd uimode night yes` / `no`).
- **E2.** With Carlink in front, flip the mode.
  - Pass: `host_night_mode source=application`, then `night_mode trigger=HOST_CHANGED action=SENT`, and CarPlay changes appearance.
- **E3.** With Carlink in background, flip the mode, then return. Pass as E2.
- **E4.** Start CarPlay at night.
  - Pass: `night_mode trigger=PHONE_SESSION_STARTED action=SENT night=true`, and CarPlay starts dark.
- **If the display changes but the night flag never changes,** the head unit is not publishing day/night to Android (§25). Save `dumpsys uimode` and `dumpsys car_service --services CarNightService`.

## 23. Known limitations

- **No runtime evidence.** Every behavioural claim about the vehicle is unconfirmed. **[Blocked by missing hardware access]**
- **Partial build.** `MainActivity`, `MediaSessionManager`, the Compose UI, the merged manifest and R8 were not compiled, and `CarlinkManager` only partly (§19). A compile error there would surface only in the full Gradle build. **[Verified by build output]**
- **Diagnostics tab in release builds.** It shows status rows, the endpoint probe and the export, including the Firebase project and app IDs, which are not secrets. The proof controls and the forced crash are debug-only. **[Verified by code]**
- **`google-services.json` is absent.** Which Firebase project receives reports depends on the builder. **[Verified by code]**
- **Android 10 was not examined.** Some units may run Android 10 (API 29, the app's minSdk). New API calls are version-guarded for API 29, but AOSP 10 behaviour was not compared. **[Verified by code]**
- **The USB prompt recurs.** It appears on each connection, as in the archive; the app-side attempt to avoid it was removed (§28). **[Verified by code]**
- **Assistant selection is manual.** A system update, a profile change or a factory reset can revert it. **[Likely but not yet verified]**
- **`KEYCODE_MUTE` stays unmapped** until the vehicle shows which key the hang-up button sends (§14). **[Verified by code]**
- **The VHAL night-mode fallback is not implemented** (§25). **[Verified by code]**
- **The journal is app-private.** Uninstalling the app deletes it; export the bundle first. **[Verified by code]**

## 24. Remaining risks and clear next actions

**Risks.**
- **A play/pause press can end a call.** Media-session routing ends a CarPlay call if a button that sends `KEYCODE_HEADSETHOOK` is pressed during the call. This matches Android's headset convention, and outside calls the key keeps its play/pause meaning. **[Verified by build output]**
- **A GM projection handler would block the voice fix.** If one exists, the voice route cannot work without GM (§17). **[Blocked by missing platform access]**
- **Crashlytics volume cap.** Non-fatals are capped at 6 per process, so later events in a long session reach only the journal. **[Verified by build output]**

**Next actions, in order.**
1. Build locally:
   - Put the Firebase `google-services.json` in `app/`.
   - Run `./gradlew :app:assembleSideloadDebug :app:testSideloadDebugUnitTest :app:lintSideloadDebug`.
   - Then run `./gradlew :app:assembleSideloadRelease` to exercise R8 and the Crashlytics mapping upload.
   - Fix anything the build reports in the files listed as not built in §19.
2. Install the debug build, restart the head unit with End Call held about 20 seconds in Park (§29), then run §22 and the §29 checks in the vehicle.
3. Export the support bundle and save the `dumpsys` outputs listed in §20.
4. Decide from the evidence:
   - **USB, a prompt on every connection with a fixed handler (`platform_usb_routing handler=…`):** take it to GM (§17).
   - **USB, `descriptor_drift`:** Auto Box firmware (§17).
   - **Voice, no `assistant_session_shown` while Carlink holds the role:** a projection handler; take it to GM (§17).
   - **Calls, the hang-up button arrives as `KEYCODE_MUTE` and the vehicle has a separate mute:** add `KEYCODE_MUTE` to `SteeringWheelKeyMapper` as an end-call intent, with a test.
   - **Calls, nothing arrives:** vendor key remap (§17).
   - **Day/night, the night flag never changes while the display does:** implement the VHAL fallback (§25).
   - **Wheel media keys, "Car media services that reached the session" still reads `none` after presses on a freshly restarted head unit:** GM's media services are not reaching Carlink's session. Check the journal for `media_controller_rejected` and for `media_session_released` records between presses.
5. Once A3 or A5 succeeds, record the console screenshot (session ID, version, package) in this report's §6.

## 25. Night/day mode ("night/light mode won't change")

### Event timeline

| Step | Where (12.1; 14) | What happens |
|---|---|---|
| 1 | Vehicle light sensor or headlamps → VHAL `NIGHT_MODE` (`0x11200407`) | Read permission `CAR_EXTERIOR_ENVIRONMENT` (`PropertyHalServiceIds12.java:470-471`; `PropertyHalServiceIds13.java:490-491`) |
| 2 | `CarNightService` (`CarNightService12.java:93`, `:113-114`; `CarNightService14.java:95`, `:115-116`) | Applies the value to `UiModeManager` **only** when its forced mode is "sensor"; a display forced to day or night ignores the sensor |
| 3 | `UiModeManagerService` (`UiModeManagerService12.java:422`, `:1537`; `UiModeManagerService14.java:482`, `:1716`) | On automotive, applies the change immediately; the new `Configuration.uiMode` night flag goes out |
| 4 | Process delivery (`WindowProcessController12.java:1376-1397`; `WindowProcessController14.java:1601-1614`) | Android 12 sends the configuration to every process with a live thread; Android 14 defers it for cached processes until they become active |
| 5 | Activity delivery (`ActivityRecord12.java:8408`; `ActivityRecord14.java:9516-9519`) | A stopped or invisible activity is **skipped**; it catches up when it becomes visible |
| 6 | Carlink, process-wide listener (`CarlinkManager` `hostConfigurationCallbacks`, registered on the application context) and `MainActivity.onConfigurationChanged` | `host_night_mode night=… source=application|activity uiMode=…` |
| 7 | `NightModeSync` | Decides whether to send (rules below); `night_mode trigger=… action=SENT|SEND_FAILED|SKIPPED reason=… phoneSessionLive=…` |
| 8 | Auto Box → phone | `ENABLE_NIGHT_MODE` (16) or `DISABLE_NIGHT_MODE` (17); the phone re-themes CarPlay |

Steps 1–7 are **[Verified by code]**. Step 8, which depends on the Auto Box relaying the command and on the phone's CarPlay Appearance setting, is **[Blocked by missing hardware access]**.

### Root cause

These three are all in the archive's implementation. **[Verified by code]**
1. **The only write happened before a phone existed, and it blocked every later write.** The state was sent once, straight after the adapter init sequence, while the screen still read "Waiting for phone…". Later writes of the same value were suppressed for the rest of the session. Nothing in the repository shows that the adapter keeps a pre-phone command for the phone that connects later. If it does not, a head unit that is already dark when CarPlay starts never tells the phone, and the dedupe blocks every retry until the vehicle flips to day and back.
2. **Only the activity listened.** Configuration changes are not delivered to a stopped activity (step 5). A change while Carlink was behind another app, which is the normal case while driving with the GM home screen up, was never seen until Carlink came back to front.
3. **The value came from the activity's configuration,** which lags the process configuration while the activity is stopped.

Possible external causes, independent of those defects:
- The display is forced to day or night in GM's settings (step 2). **[Blocked by missing hardware access]**
- GM drives its display theme without `UiModeManager`. **[Blocked by missing hardware access]**
- The Auto Box firmware ignores commands 16 and 17. **[Blocked by missing hardware access]**
- The phone's CarPlay Appearance is fixed to dark. **[Likely but not yet verified]**

### Fix

`NightModeSync` rules: **[Verified by build output]**
- **Adapter ready:** send the host state as a primer. This is harmless if the adapter drops it.
- **Phone session started** (first video frame): send the host state unconditionally. This is the only write known to have a phone behind it.
- **Host changed:** send only if the value differs from what the current phone session was last told. AAOS delivers configuration changes in bursts and through two paths, and the phone re-themes its whole UI on each command.
- **Session ended:** forget everything except the host state.
- A failed write is not remembered, so the next trigger retries it.

Wiring:
- A process-wide `ComponentCallbacks` is registered on the application context in `CarlinkManager`'s constructor and removed in `release()`.
- The activity path is kept; both paths feed the same policy.
- The host value is read from `applicationContext.resources.configuration`.
- Every decision is journaled under `CL.THEME` and shown in the Diagnostics Day/night rows.
- `night_mode_sent` is set as a Crashlytics key.

All of that wiring is **[Verified by code]**.

### Not implemented: VHAL fallback

If step E1 of §22 shows the vehicle display switching while "Configuration night flag (process)" never changes, the head unit is not publishing day/night to Android.

**The fallback:**
- Read VHAL `NIGHT_MODE` through the `android.car` library (`useLibrary("android.car")` and a runtime availability check), with `CAR_EXTERIOR_ENVIRONMENT`, which is a normal permission.
- Feed it into the same `NightModeSync.onHostNightMode`.

Whether the vehicle needs it has not been checked, and adding it without that evidence would be an untested guess, so it is left undone. **[Likely but not yet verified]**

### Validation

§22 step E. With ADB: `adb shell cmd uimode night yes` and `no`, with Carlink in front and behind. Expect `host_night_mode` and `night_mode … action=SENT` for each flip, and `night_mode trigger=PHONE_SESSION_STARTED action=SENT` at the start of every CarPlay session.

## 26. Performance pass

Requested after the report: make the app faster and more efficient without introducing errors. No head unit or profiler was available, so the pass was limited to what the code and off-device measurement can prove. Nothing documented as tuned on hardware was changed.

### What was examined

The USB read loop and its hand-off of video to the decoder; the audio path from USB into the per-stream ring buffers and the playback thread; microphone capture; touch input; the logging on each of those paths; and the work the diagnostics layer (§7) does at startup and per message.

### Findings

- **The media paths were already optimized in the archive.** Video frames pass from the USB read thread to the decoder through pre-allocated, recycled buffers, audio goes through lock-free ring buffers, and per-frame performance logging sits behind debug-only gates. What remains is small: one routing object per audio packet, and detailed video logging that runs only until the first keyframe and for 3 s after each codec start. **[Verified by code]**
- **The diagnostics added in §15 cost nothing per frame.** Journal writes on per-message paths happen only on a state change (session start, voice mode, call status). At startup, journal file work, the boot count and the platform exit history run on the journal's own thread. **[Verified by code]**
- **USB writes could reach the adapter out of order.** `AdapterDriver.send` started a new coroutine on the shared `Dispatchers.IO` pool for every message. The mutex in `UsbDeviceWrapper.write` stops transfers overlapping but not reordering, because the coroutines race to the lock. The graceful teardown sends `DisconnectPhone`, `CloseDongle` and optionally `RebootAdapter` back-to-back, in an order taken from USB captures. Touch events took an extra hop onto the pool in `CarlinkManager.sendMultiTouch` before reaching `send`. **[Verified by code]**

An off-repo JVM experiment replayed both patterns with the app's kotlinx-coroutines 1.10.2, the same launch-and-mutex structure, and a simulated 100 µs bulk transfer. **[Verified by build output]**

| CPU cores | Teardown sequences out of order, before / after | Inversions in a 20,000-message backlog, before / after | Backlog drain time, before / after (floor 2,000 ms) |
|---|---|---|---|
| 14 | 696 / 0 of 3,000 | 1,523 / 0 | 2,112 / 2,037 ms |
| 4 | 326 / 0 of 3,000 | 1,551 / 0 | 2,156 / 2,061 ms |
| 2 | 127 / 0 of 3,000 | 224 / 0 | 2,226 / 2,071 ms |

For touch events 1 ms and 8 ms apart, the median time from the call to the start of the write fell by 11–20 µs. The old pattern reordered touch events only at 250 µs and 1 ms spacing (at most 6 of 2,999); the new one never did. Tail latency was dominated by scheduling noise in both and is not claimed as an improvement. **[Verified by build output]**

Whether reordering ever happened in the car, and how the Auto Box reacts to a reordered teardown, has not been observed. **[Blocked by missing hardware access]**

### Changes

- **`protocol/AdapterDriver.kt`:** every transfer is queued on one write lane, `Dispatchers.IO.limitedParallelism(1)`, so transfers run one at a time in the order `send` was called. `send` still never blocks its caller. The lane has no thread of its own and nothing to shut down, so writes queued before `stop()` are still attempted. The class and `send` KDoc describe this. Compiles with no warnings in the harness. **[Verified by build output]**
- **`CarlinkManager.sendMultiTouch`:** calls the driver directly instead of first hopping to `Dispatchers.IO`. `send` only queues the transfer, so the UI thread still never waits on USB, and the Android Auto MOVE throttle now runs on one thread. Type-checks in the partial `CarlinkManager` compile (§19). **[Verified by build output]**

### Deliberately not changed

- The 120 ms spacing of the init messages, the keyframe request cadence, the audio buffer sizes (`AudioConfig`) and the `Timer`-driven microphone capture (`app/build.gradle.kts`, lint block) each carry comments recording a firmware requirement or measurements on hardware. **[Verified by code]**
- The small per-packet allocations (one routing object per audio packet, a couple of small buffers per microphone chunk or touch event) come to at most a few hundred short-lived objects per second. Removing them would mean editing hardware-tuned code for no measurable gain. **[Likely but not yet verified]**
- `CarlinkManager.stop()` queues the teardown messages and closes USB straight away, so a queued transfer can still lose the race with `close()`. This predates the change, and the lane does not make it worse. **[Verified by code]**
- A bounded wait for the lane to drain would close that race. Whether the Auto Box currently misses the teardown needs a USB capture first. **[Blocked by missing hardware access]**

### Vehicle validation

- CarPlay and Android Auto: taps, drags and scrolling respond as before, with no stuck or jumping touches.
- Siri and a phone call: microphone audio stays clean for at least a minute.
- Disconnect from the app: the phone leaves CarPlay within a few seconds and reconnects normally afterwards.
- `Errors: TX=` in the adapter's stop summary counts writes that did not complete; a rise compared with earlier logs would point at this change.

Further gains need measurements from the head unit: a Perfetto system trace while CarPlay streams, and `dumpsys gfxinfo com.<OWNERAPPID>.carplayfull` for UI frame times.

## 27. Build 156: wheel buttons stopped, adapter search flips status

Written before the connection failure in §28 was reported; read that first.

Reported after installing build 156: next, previous, play/pause and mute on the wheel stopped working (next, previous and mute worked in the previous build); voice, answer and hang-up don't work; volume does. Before connecting, the status flips between searching, not found and reconnecting. A Crashlytics export from that session was supplied. The baseline for comparison is the original project, lvalen91/Carlink main at revision 145.

### What the Crashlytics export shows

- In the two minutes before the event, the app process ended three times: the package was replaced (install), app data was cleared, and the adapter settings' Tier-3 restart killed it 0.4 s after opening a fresh main screen. Tier-3 is the original `AdapterConfigurationDialog` path for a GPS, Wi-Fi band or cluster-navigation change: stop the session, relaunch, kill the process, and reboot the adapter only if GPS forwarding changed. **[Verified by log]**
- The new process created its media session 1 s after the kill, found the adapter without USB permission and asked for it. The prompt is expected after clearing data, and the platform's USB handler still owns attach routing (§10). **[Verified by log]**
- The event was recorded 2 s after launch, at the permission request. It holds no key or media-button records, so it says nothing about the buttons. **[Verified by log]**
- The head unit had been up 36 minutes but awake for only 16 (`elapsedRealtime` against `uptimeMillis`), so it had spent about 20 minutes suspended without rebooting. **[Verified by log]** Turning the truck off therefore most likely suspends the head unit rather than restarting it. **[Likely but not yet verified]**

### Comparison with the original

- **Wheel media keys.** Next, previous and play/pause go from the vehicle's media controller through the Media3 session, `UsbAdapterPlayer`, the `MediaSessionManager` player callback and `CarlinkManager.sendKey` to `AdapterDriver`, as in the original. The fork adds a `media_transport` journal record before each forward, plus the `onMediaButtonEvent` override. The override maps only the voice and call key codes (§13) and hands every other key to the Media3 default. Checked against the Media3 1.10.0 source, a media key takes the same path as in the original. **[Verified by code]**
- **Keys at the window.** The original has no key handling in `MainActivity`. The fork's `dispatchKeyEvent` passes every media key to the default handler unchanged. **[Verified by code]**
- **Writes to the adapter.** `AdapterDriver.send` queues each write on the ordered lane (§26); the original wrote synchronously. Touch input uses the same path. **[Verified by code]**
- **The only place the fork keeps a wheel key from the vehicle** is the call keys. End-call and the headset-hook key go to CarPlay as hang-up or answer while the call state is ringing, dialing or active (§13). That cannot affect next or previous. **[Verified by code]**

No code difference explains next, previous and mute failing together. **[Verified by code]**

### Leading explanation

The original documents a failure on this platform. After the app is force-stopped and relaunched, the new media session gets a new token and system media consumers do not rebind to it, so CarLauncher's media card and the cluster go blank. Its README calls this the one unfixed case and says there are "no known ways for third-party apps to fix" it; the head-unit-reboot and config-change cases are handled. Clearing app data force-stops the app, and the export shows that happening just before the test. `UsbAdapterPlayer` also notes an ~88-second lazy-bind window on GM's side.

Next, previous and mute (a pause) all reach Carlink through a system media controller, so one that is stale or not yet bound drops all three. Volume doesn't use the media session and keeps working. That GM delivers wheel media keys through that controller is not proven. **[Likely but not yet verified]** §29 adds outside evidence for this: another fork on gminfo3.7 restored skip and previous by stopping its media session from being torn down, which Reset Cluster also did in this fork.

### Status flips while connecting

The fork keeps retrying when no adapter appears. It shows "Searching for adapter..." for up to 60 s, then "Adapter not found", then "Reconnecting (n/5)...", then searches again, and it also reconnects after any session error. The original showed "Adapter not found" and stopped until the adapter was replugged. So while the adapter reboots or re-enumerates, for example after a Tier-3 restart, the status cycles through these texts. **[Verified by code]**

The export doesn't show which of these happened on this connect. The journal records it: `adapter_not_found`, `session_error`, `no_initial_response`, `bus_snapshot`, and `connect_attempt` with its origin. **[Blocked by missing hardware access]**

### Fork changes that differ from the original (not made in this work)

- **Drift control in `DualStreamAudioManager`.** Whenever a playing stream (media, Siri, call or alert) has more than 250 ms buffered, it discards audio back to about 150 ms. The original buffers up to the configured capacity (500–1,000 ms), and its README rule for audio is "Late == fill, Buffer aggressively, Never stall". The discard can cut audio audibly, including mid-call. **[Verified by code]**
- **Release signing.** Release builds are signed with the debug key (`app/build.gradle.kts`). **[Verified by code]**
- **Automotive feature.** The manifest marks `android.hardware.type.automotive` as not required; the original requires it. **[Verified by code]**

None of these has been changed without the owner's decision.

### Vehicle validation

1. Restart the head unit fully. Turning the truck off most likely only suspends it. GM's method (§29): in Park, hold End Call about 20 seconds until the centre display turns off.
2. Connect CarPlay, play music and wait two minutes.
3. With no call in progress, press next, previous, play/pause and the mute/hang-up button.
4. In the Diagnostics tab, each press should add a `media_transport` or `media_button` line to the journal; `media_button` names the sending package. A press that adds nothing never reached Carlink. `media_transport … forwarded=true` means Carlink received the command and passed it on for the adapter. If CarPlay still doesn't react, look at the adapter or the phone. The "Last call state" row should read idle.
5. Export the support bundle.

## 28. Build 156 would not connect: the permission dialog closed by itself

**Reported.** With build 156, "Allow Carlink to access Auto Box" appeared and closed almost at once, the app showed "USB permission denied", and the cycle repeated. Tapping Allow in time did not help: the loop continued and no connection came up. After the CarPlay entry was removed from the iPhone, Carlink stopped appearing on the phone at all. The owner reports that the build before this work connected normally.

### How the comparison was made

- **The archive's code was reconstructed exactly.** Every edit this work made is recorded, and reversing them newest-first against the current files gives back the archive's text. All connection-path files reversed cleanly: `UsbDeviceWrapper`, `CarlinkManager`, `MainActivity`, `MainScreen`, `AdapterDriver` and the manifest. `UsbAuthorization` had been rewritten whole, so its archive text cannot be recovered; its callers show what the archive version provided. **[Verified by code]**
- **Upstream was compared as well** (lvalen91/Carlink main, revision 145). **[Verified by code]**

### What changed in the connection path

Apart from diagnostics, these were the only connection changes in build 156. **[Verified by code]**

| Build 156 | Archive |
|---|---|
| Before asking for permission, waited up to 8 s (2 s without a fixed USB handler) for a platform grant, whenever an attach broadcast had arrived in the last 15 s or the head unit had booted less than 2 minutes earlier | Asked as soon as the Auto Box was found |
| While the dialog was up, checked once a second whether the Auto Box was still on the bus or permission had arrived another way, and ended the request if so | Waited for the dialog's answer |
| No 30 s timeout; a 10-minute leak guard instead | Gave up after 30 s |
| When a connect attempt ended, started another at once if an attach had arrived during it (`attach_replay`) | Dropped attaches that arrived mid-connect |
| After the grant, compared the Auto Box serial with the last one (`serial_after_grant`) | Nothing |

### Why the dialog closes itself

- In AOSP 12L, SystemUI's permission dialog registers a `UsbDisconnectedReceiver` for its device, which finishes the dialog when that device detaches (`UsbPermissionActivity12.java:107`; `UsbDisconnectedReceiver.java` on android12L-release). A dialog finished without an Allow tap sends the requesting app `EXTRA_PERMISSION_GRANTED=false` (`UsbPermissionActivity12.java:141-169`). So a dialog that disappears on its own, followed by "USB permission denied", means the Auto Box left the bus while the dialog was up, or a close-system-dialogs event fired. **[Verified by code]** GM's SystemUI was not available. **[Blocked by missing platform access]**
- **Most likely sequence in build 156.** Each return of the Auto Box raises an attach broadcast, and each broadcast started a connect attempt. That attempt held the prompt back for up to 8 s. If the Auto Box resets when the host has not opened it shortly after it enumerates, it drops off the bus soon after the dialog appears. That closes the dialog as "denied", and its return raises the next attach and the next delayed prompt. The Auto Box is never opened, so it never finishes initializing and never advertises CarPlay to the phone, which matches Carlink disappearing from the phone. The archive asked immediately, so the Allow tap and the open came within seconds of enumeration. The attach replay made the retries immediate and back-to-back. **[Likely but not yet verified]** That the Auto Box resets when left unopened is not documented in this repository or observed here.

### What was done

The connection path is back to the archive's behaviour; only its journaling was kept. **[Verified by build output]**
- `UsbDeviceWrapper.openWithPermission` asks for permission immediately when it is not held. `requestPermission` is the archive's single-receiver request with its 30 s timeout, still one request at a time.
- Removed: `UsbAuthorization.awaitPlatformGrant` and its timing state, the once-a-second polling and its `PermissionOutcome` values, the attach replay in `CarlinkManager.start`, and the post-grant serial check. Also removed: the Diagnostics row that showed the grant wait, and the R8 keep rule for the deleted enum.
- `permission_dialog_closed` now records `outcome=granted | denied | timed_out | cancelled`.
- One difference from the archive remains on purpose: the permission log line no longer prints the Auto Box serial in plain text.
- Not changed: diagnostics, the steering-wheel and call-key routing, day/night, the ordered adapter write lane (§26), and the owner's own changes listed in §27.

Checks after the change: the USB, diagnostics, protocol and voice sources (125 classes) compile against the real Android API 35 with no errors or warnings. The partial `CarlinkManager` compile shows the same 120 errors as before, all caused by the packages that harness leaves out, and none in the edited lines. All 89 unit tests pass. The full Android build did not run here (§19). **[Verified by build output]**

The loop itself has not been reproduced here. Whether this restores the connection on the vehicle is **[Likely but not yet verified]**.

### Vehicle validation

1. Build and install as before (§24). If the dialog appears, tap Allow once. It should stay up until you answer it.
2. The status should go from "Searching for adapter..." through "Initializing adapter..." to waiting for the phone.
3. Re-add CarPlay on the iPhone: Settings → General → CarPlay, then choose the Auto Box, which advertises as "carlink" once Carlink has initialized it. Pairing is with the Auto Box, not the vehicle.
4. If the dialog still closes by itself, tap Mark reproduction boundary in Settings → Diagnostics, let it happen twice, and export the support bundle. The journal will show whether the Auto Box left the bus (`detach_broadcast`, `bus_snapshot`) and what closed the dialog (`permission_dialog_closed outcome=… openMs=…`).

## 29. Outside research and four follow-up changes

After §28 the owner asked whether outside sources could help, especially with the wheel buttons. Until then this work had used source code only: this repository, the upstream archive, AOSP and Media3. This section records what the upstream project, another Carlink fork developed on the same head unit, the Auto Box firmware notes and GM's support pages add. It also covers the four changes the owner approved and the limits that remain.

### Sources

Retrieved 2026-09-23. None of these is GM or Carlinkit engineering documentation except the Chevrolet page.

| Source | Last changed | What it adds | Weight |
|---|---|---|---|
| Upstream README, [lvalen91/carlink](https://github.com/lvalen91/carlink) (formerly lvalen91/Carlink) | 2026-06-16 | The voice and call wheel buttons work only with the phone paired to the vehicle over Bluetooth and the adapter's audio routing set to Bluetooth. A force-stopped and relaunched app leaves CarLauncher and the cluster on a dead session. | Maintainer's documentation |
| Upstream issue [#8 "Device disconnects"](https://github.com/lvalen91/carlink/issues/8) | Opened 2026-04-18, closed; last activity 2026-07-05 | The maintainer attributes disconnects to the Auto Box's watchdog. | Maintainer's comment |
| [enigy/carlink_native revision log](https://github.com/enigy/carlink_native/blob/main/documents/revisions.txt) | 2026-07-29 | A Carlink fork developed on gminfo3.7, with results from truck logs. Entries [165], [171], [173], [186], [188] and [190] are used below. | One independent developer's logs; not reviewed by GM |
| [lvalen91/CPC200-CCPA_resources](https://github.com/lvalen91/CPC200-CCPA_resources/tree/main/documentation) | 2026-08-27 | Auto Box firmware analysis: the start-up watchdog (`01_Firmware_Architecture/heartbeat_analysis.md`) and the `AutoResetUSB` setting — BoxSettings field 25, with its per-value behaviour and defaults in `02_Protocol_Reference/usb_protocol.md`, `01_Firmware_Architecture/configuration.md`, `06_Reference/binary_analysis/config_key_analysis.md` and `01_Firmware_Architecture/web_settings_reference.md`. | Reverse-engineered, not vendor documentation |
| [Chevrolet: Troubleshooting Google built-in](https://www.chevrolet.com/support/vehicle/smartphone-connections/voice/troubleshooting-google-built-in) | Undated | The official centre-display reboot. | GM owner support |

### Findings

- **Reset Cluster tears down the media session.** enigy [186] traced a skip and previous failure to this code path: `restartClusterBinding()` calls `finishAndRemoveTask()` on the cluster's `CarAppActivity` task, and `CarlinkMediaBrowserService.onTaskRemoved` then called `stopSelf()`. In one 6.5-hour log that gave 13 session create and release cycles and no transport commands. After the service stopped reacting to that task, skip and previous worked again on the truck (entry [188]), which also names the GM packages that route skip: `com.gm.rhmi`, `com.gm.car.media.gmcarmediaservice` and `com.gm.gmaudio.server`. This fork has the same code, reached from Settings → Reset Cluster. In AOSP 12L, `finishAndRemoveTask()` removes the task without killing the process (`AppTaskImpl12.java:57-66`, `killProcess=false`). The removal posts `cleanUpServices` with the task's base intent (`ActivityTaskSupervisor12.java:1586-1598`), which calls `onTaskRemoved` on every started service in the package (`ActiveServices12.java:4823-4849`). **[Verified by code]** That GM's services then stay on the released session rests on enigy's truck results and the upstream README. **[Likely but not yet verified]**
- **Reinstalling has the same effect as a force-stop.** Replacing the package ends the process, so the next session is new while GM's consumers may still hold the old one, as §27 describes. Chevrolet documents a reboot for Google built-in vehicles: in Park, hold End Call about 20 seconds until the centre display turns off. A service screen may appear, and nothing on it needs to be selected; the system restarts about 5–10 seconds later. **[Likely but not yet verified]** that this rebinds the wheel keys on this truck.
- **The Auto Box resets itself if it is not initialized in time.** `heartbeat_analysis.md` documents a watchdog that starts when USB connects: initialization and the first heartbeat must finish within about 10 seconds (the firmware constant is 15 s; 11.7 s was observed). Otherwise the Auto Box resets its USB connection. §28's most likely sequence depended on this step and found no documentation for it in this repository. **[Likely but not yet verified]** It comes from third-party firmware analysis and has not been observed on this truck.
- **A screen resize could cancel the first connection attempt.** enigy [165] found that the cluster's `CarAppActivity` resizes the video surface at start-up, which restarts the surface-keyed Compose effect and cancels the connection attempt inside it. This fork started its first attempt the same way. A cancelled attempt leaves the state at CONNECTING, `hasStartedConnection` stops the effect from retrying, and attaches are ignored until a detach. **[Verified by code]**
- **The adapter-silence check could fire within seconds.** enigy [190] saw it fire about 3 seconds into a session. The check counted each failed read as a full 30 s timeout, but `bulkTransfer` also returns -1 for failures that come back at once. The teardown closes the USB device, and the Auto Box re-enumerates, which brings a new permission prompt. This fork counted the same way: two failures were taken as 60 s of silence. **[Verified by code]** Neither of these two problems has been seen in the owner's logs so far.
- **"Always open" cannot persist on gminfo3.7.** enigy [171] and [173] found that the head unit never delivers `USB_DEVICE_ATTACHED` to apps, even with `directBootAware`, and that the Auto Box re-enumerates on every truck-off and wake, so each wake is a new device. This agrees with §10. **[Likely but not yet verified]** on this truck.
- **The voice and call buttons stay out of reach.** The upstream README ties them to pairing the phone with the vehicle over Bluetooth, which this project excludes. Without that, the privileges in §17 are needed. **[Requires vendor or firmware support]**

### What was changed

None of these alters CarPlay display, touch, audio or the permission flow of §28.

1. **The first connection attempt survives a screen resize.** `CarlinkManager.connect(origin)` runs `start()` on the manager's own scope, which only `release()` cancels. `MainScreen`'s surface effect and the attach broadcast path call it. `restart()` and the reconnect path already ran `start()` on the IO dispatcher and are unchanged. **[Verified by code]**
2. **Adapter silence is measured, not counted** (`UsbDeviceWrapper` read loop).
   - The loop gives up only after 60 s without a successful header read, timed on `SystemClock.elapsedRealtime()`. `adapter_silent` records the measured gap.
   - The 15 s first-response deadline is unchanged. It is now timed on the same monotonic clock instead of the wall clock, which can jump when the head unit sets its time.
   - A -1 that comes back in under 100 ms counts as a transfer failure. If the Auto Box has left the bus, the loop ends with `read_device_gone`. Otherwise it waits 200 ms and reads again, so a failing device cannot spin the thread.

   **[Verified by code]**
3. **Reset Cluster keeps the media session.** `CarlinkMediaBrowserService.onTaskRemoved` returns early when the removed task's root is `androidx.car.app.activity.CarAppActivity`. Every other task removal behaves as before. Every removal is journaled as `task_removed root=… action=kept|stopSelf|default`. Media3 says a service without ongoing playback must stop in `onTaskRemoved`, or the system crashes and restarts it (`MediaSessionService.java:721-725` in 1.10.0). That risk comes from the process being killed. It does not apply here, because `finishAndRemoveTask()` does not kill the process, and the cluster task is excluded from Recents, so it cannot be swiped away. A swipe from Recents goes through `removeTask`, which does kill the process (`ActivityTaskManagerService12.java:1961-1974`). **[Verified by code]**
4. **The wheel path shows up in diagnostics.** This is diagnostics only; behaviour is unchanged.
   - `MediaSessionManager` journals `media_controller_connected`, `media_controller_disconnected` and `media_controller_rejected` with the package name. These records cover GM (`com.gm.*`) and AAOS (`com.android.car.*`) packages only; other apps' controllers are not recorded by them.
   - It also journals `media_session_created` and `media_session_released`. The release record lists the car packages that reached that session.
   - The "Session, input and call state" section of Diagnostics gains the row "Car media services that reached the session".
   - The row lists which car packages reached the current session, not which are connected now, because Media3 1.10.0 cannot tell. It never reports a legacy browser's disconnect (`MediaSessionServiceLegacyStub`). It connects a legacy (non-Media3) controller on its first command (`MediaSessionLegacyStub.java:1024-1052`) and drops it five minutes after its last (`:130`, `:1809-1812`).

   **[Verified by code]**

### Checks

The full Android build, the Compose files and the vehicle remain unchecked (§19). **[Verified by build output]**
- **USB and diagnostics harness:** `%TEMP%\carlink-compile`, 125 classes including `UsbDeviceWrapper`, `LiveDiagnostics` and `DiagnosticsSnapshot`, builds with no errors or warnings.
- **New media harness:** `%TEMP%\carlink-compile-media` compiles the whole media package against Media3 1.10.0 from Google Maven, with Guava 33.3.1-android and lifecycle 2.5.1 (Media3's compile dependencies) and stubs for `R`, `MainActivity` and the Java `LogCallback`.
  - `MediaSessionManager`, `UsbAdapterPlayer` and `AlbumArtCache` compile without errors.
  - `CarlinkMediaBrowserService` shows two errors, both on unchanged `getSystemService(NotificationManager::class.java)` calls. They come from the strict `android.annotation.Nullable` in the harness's framework jar.
  - A pre-change copy of that file shows the same two errors, 19 lines earlier. That copy was rebuilt by reversing this change's edits, and the 19 lines are the ones this change added above them.
- **`CarlinkManager` harness:** the same 120 errors as before, with messages identical once line numbers are ignored.
- **Unit tests:** 89 passed, 0 failed.
- **Not compiled:** `MainScreen`, a Compose file.

### Vehicle validation

1. Build and install as before, raising the version code.
2. After every install, restart the head unit with Chevrolet's method: in Park, hold End Call about 20 seconds until the centre display turns off.
3. Open Carlink and tap Allow once if asked. CarPlay should come up.
4. Play music for two minutes, then press next, previous and play/pause.
5. In Diagnostics, check "Car media services that reached the session".
   - It should list GM packages such as `com.gm.car.media.gmcarmediaservice`.
   - If it reads `none` after the presses, no car media service reached this session.
   - Each press should also add a `media_transport` or `media_button` journal line.
6. Tap Reset Cluster.
   - The journal should show no `media_session_released` after it. With CarPlay connected it should show `task_removed root=cluster action=kept`.
   - The wheel buttons should still work.
   - On builds before this one, avoid Reset Cluster.
7. If anything fails, tap Mark reproduction boundary, reproduce it, and export the support bundle.

### Considered and not changed

- **`AutoResetUSB`.** BoxSettings field 25, an Auto Box setting that persists to the adapter's `/etc/riddle.conf` (default 1). At 1 the adapter power-cycles its own USB controller to recover from a USB error; at 0 the interface stays initialized but, per the firmware notes, "if USB enters a bad state, only a physical unplug or full adapter reboot recovers it" (`06_Reference/binary_analysis/config_key_analysis.md`, `01_Firmware_Architecture/configuration.md`). The owner was offered this and chose to keep the default, which is the recommendation, for four reasons: (1) the app has never sent this field, so the last known-good build ran at the default of 1 — setting 0 would be a new deviation from what worked; (2) it cannot fix the per-wake permission prompt, which comes from the head unit power-cycling the USB bus on sleep, not from the adapter (§10); (3) its one benefit — avoiding re-enumeration when the app closes the connection mid-session — is already covered by the surface-scope and measured-silence fixes above, which stop the app from tearing the connection down spuriously; and (4) setting 0 removes the adapter's USB self-recovery, risking a state that needs a physical unplug. The setting is also reachable from the adapter's own web configuration page if the owner ever wants to experiment (`01_Firmware_Architecture/web_settings_reference.md`).
- **The audio drift-control setting (§27)** still awaits the owner's decision.
