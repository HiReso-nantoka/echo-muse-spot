# Audio outputs, Bluetooth input, internet radio

## Hardware (Echo Spot 1st gen / rook)

- Built-in speaker, **3.5mm stereo analog output** (line/headphone out for
  external speakers; output only, not line-in), and Bluetooth A2DP/AVRCP
  in both directions in stock firmware: stream from a phone *to* the Spot
  (A2DP sink) or from the Spot *to* a Bluetooth speaker (A2DP source).
- On the current LineageOS 18.1 v0.3, A2DP sink/AVRCP controller services
  exist but were disabled during the 2026-12 Bluetooth crash investigation
  (`pm disable com.android.bluetooth/.a2dpsink.A2dpSinkService` etc.);
  whether they were re-enabled after the 1-byte LPM patch must be checked
  on the device before Bluetooth *input* can work. The app now shows
  "BT in" availability in Settings → Audio output, which reflects what
  Android currently exposes.
- The newer rook-2026.12.8 OS advertises Bluetooth fixes in both
  directions; re-check there after any migration.

## App behaviour

- Settings → **Audio output**: Auto / Speaker / 3.5mm / Bluetooth.
  Auto keeps Android routing (normally 3.5mm > Bluetooth > speaker).
  An explicit choice steers the radio player's `MediaPlayer` via
  `setPreferredDevice`; if that device is not connected, playback falls
  back to default routing and the radio page says so. Plugging/unplugging
  the jack or (dis)connecting Bluetooth re-applies the choice live.
  Call audio routing stays with the SDK/Android and is not forced.
- The 3.5mm jack may surface as wired-headphones, wired-headset,
  line-analog, or aux-line depending on the HAL; all are accepted.
- Settings status line shows 3.5mm / BT out / BT in connected state.

## Bluetooth input uses

Once A2DP sink is enabled in the OS, the Spot becomes a Bluetooth speaker
for a phone/PC: music/podcasts from the phone play through the Spot
speaker, 3.5mm out, or onward routing, while wake word/call behaviour
stays in this app. AVRCP would let the Spot pause/skip the phone's
playback. This is an OS/profile switch, not something the app can grant
itself; the app only reports availability.

## Internet radio (TuneIn)

- Was **not** implemented before (only a placeholder swipe page).
- Now: swipe page **Radio** (default pages: weather, radio; Space can
  reorder/remove) plus Settings → Internet radio.
- Station directory is TuneIn's public OPML service
  (`opml.radiotime.com`): `Browse.ashx?c=local` for local stations,
  `Search.ashx` for category searches (NHK/jazz/classical/news/rock
  chips), `Tune.ashx` to resolve stream URLs. No account or API key;
  TuneIn's partner Platform API requires a signed agreement and is not
  used. Streams play directly from the station with mirror/format
  fallback, audio focus (a call stops the radio), and a partial wake
  lock while playing. Nothing is recorded.
