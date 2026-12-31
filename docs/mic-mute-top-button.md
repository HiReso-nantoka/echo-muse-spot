# Echo Spot (rook) top button as mic mute

User decision (2027-01-01): the device is not meant to be powered off, so
the top button does not need to stay a power button. Remapping it entirely
to mic mute is the desired route.

## How it works

- On LineageOS rook the top button is scancode 116 on the `mtk-kpd` input
  device, mapped to `POWER` by the keylayout. `KEYCODE_POWER` is handled by
  the system and never reaches apps, so no app-only change can use it.
- Remap scancode 116 in the keylayout to `MUTE WAKE`. The press then
  reaches the foreground app as `KEYCODE_MUTE`; Echo Muse (the home app,
  so normally foreground) toggles its software mic mute in
  `MainActivity.dispatchKeyEvent`. `F1` is also accepted as a fallback
  mapping if the system swallows `MUTE` on this ROM.
- Software mute (also available by tapping the standby mic icon and in
  settings, persisted across reboot):
  - wake-word detection off, calls cannot start;
  - capture-loop frames are zeroed before wake detection / call audio, so
    nothing real leaves the device even if the HAL ignores
    `AudioManager.setMicrophoneMute` (which is also set, best effort);
  - standby shows the red slashed mic + 「マイクOFF」, talk button reads
    「マイクOFF（アイコンでON）」.
- This is not the stock hardware mute: no red LED (GPIO 87 `amz_privacy`
  still undriven, see the LED investigation notes) and other apps could
  still record unless the HAL honors the global mic mute. For Echo Muse
  itself the zeroing is authoritative.

## Consequences of the remap

- Short press no longer sleeps/wakes as power; it toggles mute and (WAKE
  flag) wakes the screen if asleep, delivering the toggle.
- Long-press power menu is gone. Power off / reboot via
  `adb reboot` / `adb reboot -p`, or unplug (no battery). A very long
  hardware hold may still force-reset via the PMIC; untested.
- Volume buttons are unaffected **only if** the edited keylayout keeps
  their lines — a device keylayout replaces the whole mapping, so edit a
  copy of the effective file, never a one-line file.
- If another app is foreground, the press goes to that app / system media
  handling instead of Echo Muse. As home app this is the exception.
- OTA/ROM updates may overwrite the keylayout; re-apply after updating.

## Apply (user-run, PowerShell; `$adb` as in earlier sessions)

First discover which keylayout is effective (read-only):

```powershell
& $adb shell getevent -lp
& $adb shell "ls /odm/usr/keylayout /vendor/usr/keylayout /system/usr/keylayout 2>/dev/null"
& $adb shell "grep -H '^key 116' /odm/usr/keylayout/*.kl /vendor/usr/keylayout/*.kl /system/usr/keylayout/*.kl 2>/dev/null"
```

Android picks, in order, `/odm`, `/vendor`, `/system` `usr/keylayout/<device>.kl`
(device name from `getevent -lp`, expected `mtk-kpd`), else `Generic.kl`.
Edit the first matching device file; if there is no `mtk-kpd.kl`, copy
`Generic.kl` to `/vendor/usr/keylayout/mtk-kpd.kl` and edit that copy
(keeps volume mappings, leaves Generic untouched for other devices).

Backup first (PC copy + on-device `.orig`), then edit in place so mode and
SELinux context are preserved. Example for `/system/usr/keylayout/mtk-kpd.kl`
— substitute the actual path found above:

```powershell
& $adb pull /system/usr/keylayout/mtk-kpd.kl .\mtk-kpd.kl.orig-20270101
& $adb root
& $adb remount
& $adb shell "cp -a /system/usr/keylayout/mtk-kpd.kl /system/usr/keylayout/mtk-kpd.kl.orig"
& $adb shell "sed -i 's/^key[[:space:]]*116[[:space:]].*/key 116 MUTE WAKE/' /system/usr/keylayout/mtk-kpd.kl"
& $adb shell "grep '^key 116' /system/usr/keylayout/mtk-kpd.kl"
& $adb shell "chmod 644 /system/usr/keylayout/mtk-kpd.kl; restorecon /system/usr/keylayout/mtk-kpd.kl; ls -lZ /system/usr/keylayout/mtk-kpd.kl*"
& $adb reboot
```

If `grep '^key 116'` shows no line before editing (mapping inherited),
append it instead: `echo 'key 116 MUTE WAKE' >> <file>`.

After reboot: standby mic icon should toggle green mic ⇄ red slashed
「マイクOFF」 per top-button press, with a toast. Verify volume buttons
still work, wake word does not trigger while muted, and a call started
before muting goes silent to the other side. If the press does nothing
(system swallows `MUTE`), change the line to `key 116 F1 WAKE`, reboot,
and retest — the app accepts both.

## Revert

```powershell
& $adb root
& $adb remount
& $adb shell "cat /system/usr/keylayout/mtk-kpd.kl.orig > /system/usr/keylayout/mtk-kpd.kl; chmod 644 /system/usr/keylayout/mtk-kpd.kl; restorecon /system/usr/keylayout/mtk-kpd.kl"
& $adb reboot
```

(For the created-override variant, delete `/vendor/usr/keylayout/mtk-kpd.kl`
instead.) The PC backup `mtk-kpd.kl.orig-20270101` is the second copy;
keep it with the other device backups, do not publish it.

## adb alternative (no remap)

The exported admin receiver (DUMP permission, adb shell only) can toggle
the same software mute, e.g. for testing before remapping:

```powershell
& $adb shell am broadcast -a jp.nuits.echomuse.ACTION_TOGGLE_MIC_MUTE -n jp.nuits.echomuse/.service.AdminCommandReceiver
```
