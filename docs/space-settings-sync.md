# Space settings sync (Echo Muse設定 → Echo Spot)

Settings authored in the **Echo Muse設定** Space are reflected on the Echo
Spot automatically. The app itself has no Space credentials and never pulls:
the paired Muse reads the Space and pushes to the device over the existing
device-command channel. Nothing user-specific is baked into the app; it only
receives generic settings JSON.

## Architecture

```
Echo Muse設定 Space ──getsettings──▶ Muse (periodic check)
                                        │  revision newer?
                                        ▼
Echo Spot ◀── settings.apply_space ── paired Muse device commands
   │  validate / clamp, ignore older-or-equal revision, persist
   ▼
SharedPreferences "space_settings" + in-process change flow
   ▼
MainActivity re-renders standby in place (no restart)
```

Device commands (paired owner only, like `audio.set_volume`):

- `settings.get_space_state` → `{applied, revision, updated_at,
  applied_at_ms, elements, pages}` (`revision: -1` when nothing applied yet)
- `settings.apply_space` with params
  `{revision: <int>, updatedAt: <string>, settings: <object>}` →
  `{applied, reason, revision, updated_at, previous_revision,
  applied_fields, skipped}`. Only a **strictly newer** revision is applied;
  re-sending the same or an older revision returns
  `{applied: false, reason: "not_newer", ...}` and changes nothing, so the
  sync check can run on a plain timer and is safe to retry.

## Muse-side periodic procedure (for the scheduler / cron prompt)

Run this on an interval (e.g. every 5–15 minutes; the operator chooses):

1. Invoke the Echo Muse設定 Space action `getsettings`. It returns
   `{settings, defaults, revision, updatedAt}`.
2. Invoke the Echo Spot device command `settings.get_space_state`.
3. If the Space `revision` is **not greater** than the device `revision`,
   stop. Do not push anything.
4. If it is greater, invoke `settings.apply_space` with exactly:
   - `revision`: the Space revision (integer, unchanged)
   - `updatedAt`: the Space `updatedAt` (string, unchanged)
   - `settings`: the Space `settings` object, **unchanged**
   - Do **not** include `defaults`; do not rename or translate fields.
5. Verify the result: `applied: true` and `revision` equal to the Space
   revision. If the device is offline or the command fails, report once and
   let the next scheduled run retry — do not loop or resend in a burst.
6. Optionally re-run `settings.get_space_state` to confirm.

Suggested cron prompt (adapt the interval to taste):

> Check Echo Muse Space settings sync: call the Echo Muse設定 Space
> `getsettings` action and the Echo Spot device command
> `settings.get_space_state`. If the Space revision is newer than the device
> revision, push `settings.apply_space` with `{revision, updatedAt,
> settings}` from the Space result (strip `defaults`, pass `settings`
> unchanged) and verify `applied: true` with the matching revision. If not
> newer, do nothing. On failure, report once; do not retry in a loop.

`scripts/space-settings-payload.py` performs the payload transformation
(strip `defaults`, validate) for file-based workflows:

```sh
python3 scripts/space-settings-payload.py getsettings.json > payload.json
```

## What is applied

| Space field | Device behaviour |
|---|---|
| `elements[]` `id/x/y/w/h` | Standby element position/size on the round panel. Coordinates may be pixels on the 480×480 canvas or percents (detected from the set). Elements: `brand`, `clock`, `weekday`, `weatherIcon`, `date`, `avatar`, `alarmBadge`, `talk`, `moon`, `gear`, `account`. Missing elements keep their defaults. |
| `elements[]` `size/weight/font/opacity` | Text size (px, clamped 8–180), font weight (100–900 or names like `bold`), font family (`serif`/`mono`/`light`/`condensed`/`cursive`/…), opacity (0–1 or 0–100). |
| `elements[]` `visible/showWhen` | Visibility. `showWhen`: `always`, `never`, `night`, `day`, `alarm`; unknown values never hide an element. Safety: the settings `gear` is never hidden and keeps ≥15% opacity, so Settings stays reachable. |
| `pages[]` `id/enabled` (order) | Swipe page order after the clock page. `weather` shows real weather; `alarm` shows the Space alarm time/label; `battery` shows the real battery level; `schedule`, `radio`, `memo`, `delivery`, `nowPlaying`, `rainRadar` are placeholder pages (title + "data integration not implemented yet") until a data source exists. Swipe left = next, right = previous, Back = clock page. |
| `alarm.time/label/showOnClock/enabled` | Alarm badge (`⏰ HH:MM label`) under the clock when `showOnClock` is true. This is display only — it does not schedule or ring an alarm. |
| `weather.swipeEnabled` | `false` disables standby swipe pages entirely. |
| `weather.locations[]/activeLocationId` | The active (else `home`, else first) location's `name` becomes the local weather city when it is a concrete place name. Generic names (`自宅`, `現在地`, `home`, `current location`, …) preserve the city already set on the device. Locally set lat/lon and home SSIDs are left untouched. |
| `layout.showSeconds` | Clock shows `HH:mm:ss`. |
| `layout.pageIndicator` | Dot indicator for the swipe pages. |
| `audio.mediaVolume/musicVolume`, `audio.alarmVolume` | Applied via `AudioManager` (media / alarm stream) once per accepted revision. Values may be 0–100 or a 0–1 ratio. Local slider changes afterwards are not fought until the next revision. |
| `display.brightness` | Applied as manual system brightness (clamped to ≥5% so the panel never goes fully dark) when the app may write system settings; otherwise reported in `skipped`. Night dim still overrides while active. |

Unknown element/page ids and unimplemented fields are stored with the
settings but reported in the result's `skipped` list; they never crash the
apply. Payloads are size-capped (256 KiB) and every number is clamped.

## Not yet applied

- Actual alarm ringing/scheduling from `alarm.*` (badge + alarm page only;
  `autoStopSeconds` is parsed and stored for the future in-app alarm).
- Real data for schedule/radio/memo/delivery/nowPlaying/rainRadar pages.
- `weather.locations[].note`, `weather.detail`, multiple weather locations
  on the weather page (only the active/home city seeds local weather).
- `design` flags other than `showSeconds`/`pageIndicator` fallbacks.
- Element layout on the wide (960×480) panel: position/size are round-panel
  only; visibility/opacity/font/pages/badge still apply there.

## Manual import fallback (local only)

If the device-command route is unavailable, settings can be imported with
physical/local access. Both routes apply even when the revision is not newer
(the next newer Space revision syncs over them as usual):

1. **On device:** Settings → **Space設定 / Space settings** → **取込 /
   Import**, paste the `getsettings` result (or a bare settings object).
   The same row shows the applied revision and `updatedAt`.
2. **adb:** the admin receiver is exported only with
   `android.permission.DUMP`, so in practice only adb shell / system callers
   can use it — other apps cannot push settings this way.

```sh
# state
adb shell am broadcast -a jp.nuits.echomuse.GET_SPACE_STATE \
  -n jp.nuits.echomuse/.service.AdminCommandReceiver

# apply (base64 avoids shell quoting; --ez force true = apply even if older)
adb shell am broadcast -a jp.nuits.echomuse.APPLY_SETTINGS \
  -n jp.nuits.echomuse/.service.AdminCommandReceiver \
  --es json_base64 "$(base64 -w0 payload.json)" --ez force true
```

`scripts/space-settings-adb.sh` wraps both (`state`, `apply <file> [--force]`).
A plain `--es json '{...}'` extra is also accepted for small payloads.

## Security notes

- `settings.apply_space` / `settings.get_space_state` require the paired
  Muse owner, exactly like the existing volume/brightness commands.
- The adb fallback relies on the pre-existing DUMP-permission receiver; no
  new exported component and no `echomuse://` deep link were added, so
  arbitrary apps cannot inject settings.
- Settings are stored only in the app's private SharedPreferences. Weather
  place names follow the existing local-only weather storage.
