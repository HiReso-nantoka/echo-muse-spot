# Echo Spot (rook) port — status notes

This fork adapts echo-muse (originally for Echo Show 5, 960x480 landscape)
to the first-generation Echo Spot (`rook`, 480x480 round display) running
LineageOS 18.1 v0.3 (`lineage-18.1-20251108-UNOFFICIAL-rook`).

Status as of 2026-12-28: **working on real hardware, including BLE
pairing.** The Bluetooth HCI timeouts that originally blocked pairing
were fixed with a one-byte patch to `libbt-vendor.so` (see below).
Pairing succeeded for two accounts, and voice calls run on the device.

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
4. **Japanese glyph forms** (`d17068a`) — locale forced to ja-JP so
   unified kanji render with Japanese glyph forms.
5. **Call silence timeout doubled** (`c898eed`) — 7/15/30s becomes
   14/30/60s (start / after speech / after a question).
6. **Standby clock and ambient light** (`79e8da2`, `4c7ef3a`) — clock
   pinned to Asia/Tokyo regardless of device timezone; lux readout in
   settings and standby auto-dim in sustained darkness.
7. **Night / auto-dim fixes** (v0.2.4-beta.9) — TYPE_LIGHT is on-change,
   so a constant 0 lx delivered one event and the 3s sustain never
   completed: auto-dim now re-evaluates on a timer with the last smoothed
   lux (and finishes smoothing toward the raw reading), engaging in
   constant darkness and leaving in constant brightness. Settings are
   exempt from auto-dim so they stay readable (explicit manual night
   still dims them). The sun/moon button reflects the effective dim
   state; tapping the sun brightens and suppresses auto-dim for
   15 minutes (ending early once the room is bright again, or when the
   moon/manual night is tapped), after which a still-dark room
   auto-dims again. Calls remain exempt from both dim levels.
8. **In-app updates** — settings row checks this repository's GitHub
   Releases, verifies SHA-256 and the signing certificate, then opens
   the system installer.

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

## Bluetooth HCI timeout — root cause and fix

Originally, BLE pairing never became discoverable: the Bluetooth
process repeatedly aborted with `hci_timeout_abort` (HCI command
response timeout), including before pairing started. The cause is the
BCM43569 UART sleep mode: the ROM's `vnd_rook.txt` does not set
`LPM_SLEEP_MODE`, so `libbt-vendor.so` is built with sleep mode enabled,
and the controller stops responding over UART. A runtime
`bt_vendor.conf` cannot change this (this libbt build accepts no LPM
keys there).

Fix: one-byte patch in `/vendor/lib/libbt-vendor.so`. The
`bt_lpm_param_t lpm_param` initial value in `.data` starts with
`sleep_mode = 01`; changing that byte to `00` makes the Write Sleep
Mode vendor command (`0xFC27`) disable UART sleep. On the v0.3 build
the byte is at file offset `0x38d8`; verify against your own build
(the 12-byte sequence `01 01 01 01 01 01 01 00 00 00 00 00` referenced
by `hw_lpm_enable`) before patching.

Applying it:

- Temporary: bind-mount the patched library over
  `/vendor/lib/libbt-vendor.so`, then restart the Bluetooth HAL process
  (a BT off/on toggle alone does not reload the library). The mount
  disappears on reboot.
- Permanent: back up the original library, `adb remount`, replace the
  real file with the patched one (mode 644, vendor SELinux context),
  then reboot and confirm pairing still works.

With the patch in place, new `hci_timeout` crashes stopped, the gadget
became discoverable, and pairing completed. The
`android.hardware.bluetooth_le.xml` retrofit above is still required
on v0.3.

## Verified on hardware

- Round layout on standby, call, setup, and settings screens.
- BLE pairing for two accounts (A/B profile switching) after the
  Bluetooth patch; voice calls with captions on the round display.
- Token registration via `scripts/set-sdk-token.ps1 -OpenPairing`.
- Not yet verified: ambient-light auto-dim behavior, in-app update
  install flow, and Bluetooth patch persistence across reboot
  (permanent file replacement planned).
