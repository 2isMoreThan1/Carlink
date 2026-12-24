# Carlink

Carlink is a native Kotlin rewrite of the original [Flutter Carlink app](https://github.com/lvalen91/carlink_flutter). It brings Apple CarPlay and Android Auto to Android Automotive (AAOS) head units through a USB Carlinkit CPC200-CCPA adapter and can show turn guidance on the GM instrument cluster.

## Requirements

- AAOS 10 (Android 10) or higher.
- Carlinkit [CPC200-CCPA](https://www.carlinkit.com/ccpa). The app targets the Carlinkit `2025.10` firmware line; an optional custom adapter firmware (OCBM, see below) unlocks extra features.

**Compatibility:** Carlink is developed on a 2024 Chevrolet Silverado with a GM Info 3.7 (Intel) head unit. CarPlay gets the most testing. Android Auto has had basic testing with a Pixel 10. Other head units and HUD behavior are unverified.

## Quick start

Set up while parked. Stock firmware works for CarPlay and Android Auto. The optional OCBM firmware described below is for CarPlay; stay on stock if you need Android Auto.

### 1. Flash the adapter to OCBM 3.0.0 (optional)

OCBM restores richer CarPlay navigation details, including lane guidance on compatible adapters. These steps are for a **Carlinkit CPC200-CCPA (A15W)** on stock firmware **`2025.10.15.1127`**. For an adapter already running OCBM, see the [release's upgrade notes](https://github.com/enigy/ocbm/releases/tag/installer-3.0.0) instead. The upstream release is intended for U.S. vehicles; see its regional Wi-Fi note before installing.

1. Download `A15W_Update.img` and `A15W_Update.img.sha256` from the [OCBM 3.0.0 release](https://github.com/enigy/ocbm/releases/tag/installer-3.0.0). Verify the image against the published checksum.
2. Format a USB flash drive as **FAT32**, with at least **64 MB free** for the backup, and copy `A15W_Update.img` to its root.
3. With the adapter unpowered, plug the flash drive into the **adapter**, then power it on. Leave it connected and powered for about two minutes while it updates and restarts.
4. Open `OCBM_RESULT.txt` on the flash drive and confirm it says `INSTALLED`. If it says `REFUSED` or `STOPPED`, read the reason and consult the release notes before retrying.
5. Keep `OCBM_BACKUP` private: it contains your adapter's factory flash and pairing credentials. Leave the stock firmware fallback in place.

### 2. Install the HUD turn-arrow companion

Install the companion only if you want custom turn arrows with the **Play build** on GM Info 3.7. Skip this step for the **sideload build**, which includes the same icon provider. Android allows only one app to register that provider.

For the source builds below, install Android SDK 36 in Android Studio. The [Gradle daemon configuration](gradle/gradle-daemon-jvm.properties) specifies JetBrains JDK 21. Set your application's package segment as described in [Choosing `<OWNERAPPID>`](#choosing-ownerappid).

1. Build the companion with `./gradlew :hud-companion:assembleDebug`. The debug-signed APK is at `hud-companion/build/outputs/apk/debug/hud-companion-debug.apk`.
2. Copy the APK to a USB flash drive and open it with the head unit's **Files** app. If Files isn't accessible directly, install the Play app in step 3 first, then open Files through **Carlink → Settings → App Control → Open Files**. Allow Files to install apps if prompted.
3. Install the APK. The companion is version 1.2 (`com.<OWNERAPPID>.carplayfull.hud`) and has no launcher icon. Configure it through Carlink after installation.

### 3. Install the Carlink Play app

1. On the **head unit**, open **Google Play Store**, search for **Carlink**, and install or update `com.<OWNERAPPID>.carplayfull` if available for your vehicle and account. Companion 1.2 requires build **174 or newer**. If you don't see the listing, see [Building from source](#building-from-source).
2. Open Carlink, plug the adapter directly into a USB data port on the head unit, and grant USB access when prompted. Pair your phone with the adapter.
3. For cluster or HUD guidance, turn on **Cluster Navigation** in Carlink's **Adapter Configuration**, restart the head unit, and start a route on your phone through CarPlay or Android Auto.

### Connection tips

- **Wired iPhone on OCBM:** plug the unlocked iPhone into the CPC200-CCPA's USB port with a data cable. If wireless CarPlay is already active, use **Settings → Control → Use iPhone Cable** to restart in wired-only mode (**Use Wireless CarPlay** returns to wireless).
- The Carlink tile in the CarPlay app grid opens Carlink settings. CarPlay follows the head unit's driving restrictions for the on-screen keyboard. Protected Apple TV video needs a supported CarPlay video receiver.
- For **lane guidance** on a lane-capable OCBM dongle, connect the dongle directly to the head unit by USB and allow Carlink to access it; with **Cluster Navigation** enabled Carlink detects the OCBM USB ID and requests lanes. If the setting changes, use **Reset Device**. **Settings → Diagnostics** shows the dongle's USB identity and whether the lane block arrived.

## Current limitations

> [!IMPORTANT]
> **Cluster song metadata.** Due to an AAOS bug, song info on the cluster can go blank. Boot/auto-launch, head-unit reboot, and adapter config-change cases are fixed and repopulate the card. The remaining case is force-stopping the app and relaunching it: the OS-side CarLauncher controller is nulled when the session is destroyed and never rebound (an AOSP limitation), so third-party apps can't fix that last case. Installing a new build ends the app the same way — after each install, restart the head unit (in Park, hold the wheel's End Call button ~20s until the center display turns off). Settings → Reset Cluster no longer ends the session. See [the investigation report](documents/reference/diagnostics_usb_voice_call_theme_report.md), §29.

> [!IMPORTANT]
> **Navigation detail.** On stock adapter firmware the adapter strips iPhones' rich nav data down to basic maneuvers; the OCBM custom firmware (above) restores full iAP2 route info, and Carlink generates maneuver icons (including roundabouts) on-device from that geometry. Android Auto provides its own maneuver images, which are forwarded to the cluster. On GM VCU radios (Bosch VCUNH1 — most EVs and newer ICE vehicles) on AAOS 14+, the cluster ignores app icons and draws its own glyphs from the maneuver type.

> [!IMPORTANT]
> **Steering-wheel voice button → Siri.** AAOS never delivers the wheel's voice key to ordinary apps; `CarInputService` takes it, and only the digital-assistant fallback is reachable by a third-party app. Set **Settings → Apps → Default apps → Digital assistant app → "Carlink (Siri via CarPlay)"** so the voice button opens Siri in the CarPlay session. This replaces the vehicle's assistant for every voice-button press, not just while projecting; with no phone connected nothing happens (the app logs it and does not fall back). Leave the setting alone to keep the vehicle's assistant. See the report, §11–12 and §22.
>
> **Hang-up button.** Context-aware when the key reaches Carlink: rejects a ringing CarPlay call, ends an active one, and otherwise is left to the vehicle (so it still mutes). Whether it reaches Carlink depends on the head unit's key code — Android's window manager consumes `KEYCODE_ENDCALL` before any app sees it. Every key that does reach Carlink is recorded in the Diagnostics journal (`CL.INPUT`). See the report, §13–14.

> [!TIP]
> **Audio routing.** Before reporting audio issues: disconnect and forget the phone and vehicle from each other's Bluetooth. The adapter routes both microphone input and audio output through itself by default — make sure you granted the app microphone access.

## Logging to USB

In **Settings → Logs → USB log export**, pick a folder on a USB drive and enable **Automatically copy support logs**. Carlink saves the folder grant and copies a redacted support snapshot when projection ends; if the folder is unavailable it keeps a pending snapshot and retries at the next session end, on storage mount, or at app start. The same drive can hold the HUD companion APK. Various log levels are available to narrow troubleshooting. OS restrictions apply.

## Building from source

Install Android SDK 36. Replace `<OWNERAPPID>` with a valid Android package segment in [app/build.gradle.kts](app/build.gradle.kts) and [hud-companion/build.gradle.kts](hud-companion/build.gradle.kts) — see [Choosing `<OWNERAPPID>`](#choosing-ownerappid). Register the resulting main app ID in your own Firebase project. Download its Android configuration to `app/google-services.json`; the client entry in that file must carry the same package name. Git ignores this local file. Both the main app and its unit tests require it.

### Choosing `<OWNERAPPID>`

`<OWNERAPPID>` is literal placeholder text in the published sources, not a Gradle property or a build-time substitution: each module's `applicationId` is read straight from those two lines, so edit both before the first build.

| File | `applicationId` |
|---|---|
| [app/build.gradle.kts](app/build.gradle.kts) | `com.<OWNERAPPID>.carplayfull` — the main app |
| [hud-companion/build.gradle.kts](hud-companion/build.gradle.kts) | `com.<OWNERAPPID>.carplayfull.hud` — the HUD companion |

- Use one segment, with no dots inside it: it must start with a letter and contain only letters, digits and underscores. Lowercase is the Android convention. `myname` gives `com.myname.carplayfull` and `com.myname.carplayfull.hud`. Keep the segment identical in both files.
- Settle on it before your first install. The main app ID is the package the head unit and Play Store track, so it can't be renamed later without leaving the old app installed beside the new one. A debug-signed local build also can't replace an existing install of that package signed with a different key.
- The ID also decides which cluster icon authority the Play build declares. [app/build.gradle.kts](app/build.gradle.kts) grants the GM authority (`com.google.android.apps.automotive.templates.host.ClusterIconContentProvider`) to the Play build only for the upstream `zeno.carlink` ID; any other ID gets a private `<yourid>.ClusterIconContentProvider`, so a fork's Play build depends on the [HUD companion](#2-install-the-hud-turn-arrow-companion) to hold GM's authority for custom turn arrows. The sideload build declares GM's authority itself, whatever the ID is.
- Only the two `applicationId` lines are placeholders. The `com.carlink` namespaces and the `zeno.carlink` names in [AndroidManifest.xml](app/src/main/AndroidManifest.xml) — the `NaviVideoSourceService` component and the CarApp task affinity — are fixed names in the sources; leave them as they are.

Run `./gradlew :app:assemblePlayRelease` from the repository root. Copy `app/build/outputs/apk/play/release/app-play-release.apk` to a USB drive and open it with Files on the head unit. The local build uses a debug signing key and cannot update a Play Store installation signed with a different key.

### Running the unit tests

After the setup above, run this from the repository root:

```sh
./gradlew :app:testSideloadDebugUnitTest
```

These tests use JUnit and Robolectric and do not require an adapter, head unit, or emulator. Open `app/build/reports/tests/testSideloadDebugUnitTest/index.html` for the test report.

## Documentation

See the [technical references](documents/reference/) for details about the app, adapter, and GM head units. For questions, use the XDA thread or open a GitHub issue.

- XDA thread: https://xdaforums.com/t/carlink.4774308/

## Credits

This project builds on, and borrows insight/inspiration from, these repositories:

- [carlink (Flutter original) by lvalen91](https://github.com/lvalen91/carlink_flutter) — the app this is a native rewrite of.
- [CarPlay by Abuharsky](https://github.com/abuharsky/carplay) — original Android implementation.
- [node-CarPlay by Rhysmorgan134](https://github.com/rhysmorgan134/node-CarPlay) — protocol reverse engineering.
- [LIVI by f-io](https://github.com/f-io/LIVI) — Linux (Raspberry Pi) and macOS implementation.
- [pycarplay by Electric-Monk](https://github.com/electric-monk/pycarplay) — Python implementation.
- [Enigy Carlink (commit a7139cf)](https://github.com/enigy/carlink/tree/a7139cf565445b683f22643d1e9c008a2abb91d3) and the [OCBM installer](https://github.com/enigy/ocbm/releases/tag/installer-3.0.0) — OCBM protocol and media code, used under the Unlicense.

## License

Released into the public domain under the [Unlicense](LICENSE.txt).
