# Echo Spot (rook) port — status notes

This fork adapts echo-muse (originally for Echo Show 5, 960x480 landscape)
to the first-generation Echo Spot (`rook`, 480x480 round display) running
LineageOS 18.1 v0.3 (`lineage-18.1-20251108-UNOFFICIAL-rook`).

Status as of 2026-12-27: **the round UI renders correctly on real hardware,
but BLE pairing cannot complete** because the Bluetooth stack on this ROM
repeatedly aborts with HCI command timeouts. Details below. Opinions and
fixes welcome — see the issue draft at the bottom.

## Quick status

| Area | Status | Notes |
| --- | --- | --- |
| Round 480x480 UI | Verified on hardware | Standby, setup, and pairing screens fit inside the circle. |
| Two-account switching | Implemented, end-to-end untested | Pairing is blocked by the BLE issue below. |
| Standby account pill | Implemented | Tap shows a hint; long-press switches account. |
| Microphone | Works | Recorder captures real audio; volume is a bit low. |
| Classic Bluetooth | Works | Phone pairing succeeded. |
| BLE pairing | Blocked | Advertising never becomes discoverable; `hci_timeout_abort` repeats. |
| Camera | Not available on v0.3 | ROM publishes zero cameras. |

## How to read this document

- **Changes in this fork** lists the three separable changes and their commit hashes.
- **Device preparation notes** records ROM-level prerequisites and hardware observations.
- **Blocker: BLE advertising / HCI timeout** is the current stopping point and the evidence for it.
- **Verified on hardware** separates real-device confirmation from implementation-only work.
- **Issue draft** is a copy-ready summary for asking upstream or ROM maintainers.

## Changes in this fork

Each change is a separate commit so it can be cherry-picked independently:

1. **Round 480x480 layout** (`285d9c3`)
   - Standby: brand + time + date at top, circular avatar center,
     notification line + talk button at bottom, night/settings buttons
     inside the circle at left/right. Walk animation disabled on round.
   - Call: name/mode top, avatar center, one-line status, two-line
     subtitles, interrupt/end buttons at bottom.
   - Setup/settings: rows compressed to fit inside the circle; long status
     text ellipsized.
   - Signal frame becomes a circular ring on square screens.
   - Landscape (Echo Show) layout is unchanged; the round branch is
     selected when width <= height * 6/5.
2. **Two-account profile switching** (`639e284`)
   - Slot A = existing `filesDir/musegadget` (no migration), slot B =
     `musegadget-b`. Active slot persisted in `active-profile.txt`.
   - Each slot keeps its own identity/pairing/token, avatar cache, and
     conversation target. Switching ends any call, stops BLE pairing,
     swaps the store, and reconnects. Only one account is connected at a
     time; both logins are retained.
   - Settings screen gains an account row with a switch button.
3. **Standby account switch pill** (`a14ae3f`)
   - Small "A ⇄" / "B ⇄" pill under the settings gear on the standby
     screen. Tap shows a hint toast; long-press switches account.

## Device preparation notes (rook / LineageOS v0.3)

- The ROM lacks the `android.hardware.bluetooth_le` feature declaration,
  so LE scan/advertising APIs fail. Retrofitting
  `/vendor/etc/permissions/android.hardware.bluetooth_le.xml`
  (`<feature name="android.hardware.bluetooth_le" />`, chmod 644, after
  `adb root` + `adb remount`, then reboot) makes the feature appear in
  `pm list features`. This is necessary but, on our unit, not sufficient
  (see below).
- Microphone works (LineageOS Recorder records real audio; volume a bit
  low). Classic Bluetooth pairing with a phone works.
- `/sys/class/leds` exposes only `lcd-backlight`; the red mute LED is not
  in the LED class. The mute line appears to be GPIO 87 (`amz_privacy`,
  active low, software-driven, cuts mic + camera). Not yet driven.
- Camera: v0.3 publishes zero cameras. Current device trees contain
  camera stack configuration with real-device reports, unreleased.
- Time zone may come up as UTC; set `Asia/Tokyo` (or your zone) via
  `adb shell settings put global time_zone <zone>`.

## Blocker: BLE advertising / HCI timeout

Pairing flow: SDK token registration over ADB succeeds, the app opens the
pairing window and shows "Starting BLE advertising...", but the gadget
never appears in the phone app's Add Device scan.

Observed on device:

- `dumpsys bluetooth_manager`: `enabled: true`, adapter name set to the
  gadget name, but **0 BLE apps registered** and empty
  `mAdvertisingServiceUuids`.
- GATT server registration and service addition succeed (status=0).
  About 7 seconds later the Bluetooth process aborts:
  `hci_timeout_abort` in `libbluetooth.so` (HCI command response timeout),
  then GattService/AdapterService disconnect and restart. This repeats.
- The same HCI timeouts occur even before pairing is started, so
  advertising is not the only trigger. This matches the ROM's known
  issue: "Bluetooth works inconsistently. The stack can randomly crash
  due to the controller no longer responding to commands at random
  intervals." (BCM43569 over UART; patchram / UART sleep suspected.)
- No Bluetooth runtime overlay (RRO) is present; GattService / A2dpSink /
  Avrcp services exist and are enabled by default. This rules out the
  Show-family A2DP-sink-overlay crash-loop pattern on this unit.
- App permissions are granted. `svc bluetooth disable` from shell fails
  with a BLUETOOTH_ADMIN permission error, so a plain BT toggle test via
  ADB has not actually been performed yet.
- Related report on the same ROM: amazon-oss/releases issue #31
  (LE scan error 3, advertise error 4, "Bluetooth GATT is null").
  Current device trees add `bluetooth_le.xml`, unreleased; whether that
  also fixes GATT startup / HCI timeouts is unknown.

Next candidates:

1. Disable unused profiles (A2DP sink etc.) and see if HCI timeouts stop.
2. `bt_stack.conf` / vendor Bluetooth configuration review.
3. Advertising parameter changes (legacy advertising, TX power) — likely
   ineffective while the controller itself stops responding.
4. Wait for / test a newer rook build with the current device tree.
5. TECHO5 (Alpine + BlueZ) is known-stable for Bluetooth on this
   hardware, but that is an OS switch, not an app fix.

## Verified on hardware

- Round layout fits inside the circle on standby, setup, and pairing
  screens (photos taken 2026-12-27).
- Token registration via `scripts/set-sdk-token.ps1 -OpenPairing` works.
- Account switching UI is implemented but untested end-to-end because
  pairing itself is blocked by the Bluetooth issue above.

---

## Issue draft (for opinions)

Title: Echo Spot (rook) round UI + two-account switching; BLE pairing
blocked by HCI timeouts on LineageOS v0.3

Body:

We adapted echo-muse to the first-generation Echo Spot (rook, 480x480
round) on LineageOS 18.1 v0.3. Three independent commits: round layout,
two-account profile switching (A/B credential stores), and a standby
account-switch pill. The round UI renders correctly on real hardware.

Blocker: BLE pairing never becomes discoverable. After retrofitting the
missing `bluetooth_le` feature declaration, GATT server registration
succeeds, but `dumpsys bluetooth_manager` shows 0 BLE apps registered and
the Bluetooth process aborts with `hci_timeout_abort` (HCI command
timeout) roughly every few minutes, including before pairing starts.
Classic Bluetooth pairing and microphone work. No Bluetooth RRO is
present; profile services are enabled by default.

Questions:
- Has anyone got BLE advertising working on rook v0.3, or is a newer
  build required?
- Any known workaround for the BCM43569 HCI timeouts (profile disabling,
  bt_stack.conf, UART sleep settings)?
- Interest in upstreaming the round layout / account switching as
  separate PRs?
