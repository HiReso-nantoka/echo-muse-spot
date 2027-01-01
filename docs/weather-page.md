# Standby weather page (design note)

The standby UI is hand-rolled `FrameLayout` pixel layouts (not Compose),
with `r(wide, round)` picking coordinates for the 960x480 Echo Show panel
vs the 480x480 round Echo Spot panel.

Implemented in 0.2.2: horizontal swipe on standby toggles a second page
(weather placeholder). The gesture is consumed once movement is clearly
horizontal (>90px and >2x vertical), so tap-to-talk underneath never
fires on a swipe, and plain taps pass through unchanged. The page hides
automatically when leaving standby.

Not yet implemented: actual forecast data. That needs a location choice,
which is a user decision; no coordinates are hard-coded.

Options, in rough order of preference:

1. **City name setting + Open-Meteo geocoding.** User types/picks a city
   in Settings (or via adb/admin command); the app resolves it with the
   Open-Meteo geocoding API (no key) and caches coordinates locally.
   Forecast from `api.open-meteo.com/v1/forecast` (no key, JSON).
   Cache the last response with a timestamp; show stale data with its
   age when offline instead of an error.
2. **IP-based approximate location.** Zero setup, but accuracy and
   privacy vary by provider and it can silently be wrong.
3. **Phone/companion location.** Most accurate, but needs a channel from
   the Muse app/SDK that does not exist today.

Suggested display: current temperature + condition, today's high/low and
precipitation probability, next 3 days. Keep text inside the round safe
area (title/body/hint coordinates in `buildWeatherLayout` are the frame).
Refresh at most every 30 minutes and only while the page is shown or on
first swipe after the cache expires.

## Animated sky background (beta.9)

The standby background is a sky synced to the configured place: the
gradient follows that day's Open-Meteo sunrise/sunset (warm horizon at
dawn/dusk, blue day, dark night; fixed 06:00/18:00 clock fallback when
no forecast), with a sun arc by day and moon/stars on clear nights.
Current weather code drives particles — rain streaks, snow, drifting
clouds, fog bands, rare thunder flash — and wind speed/direction
(`wind_speed_10m`/`wind_direction_10m`) tilts and speeds them, so wind
strength is visible. Settings > 空の背景 toggles it (off restores the
lake image). Animation is ~20 fps with ≤90 particles, slows under
auto-dim, and stops (static frame) in manual night mode. Logic:
`SkyPolicy` in `ui/SkyBackground.kt`, tested by `SkyPolicyTest`.

## Weather detail page (beta.17)

Left swipe from standby opens the weather page (right swipe returns);
tapping the standby weather icon opens it too, even when Space swipe
pages omit weather. The page shows the fixed home place (resolved
privately by Muse at sync time; only home/other kind is stored),
current temperature, feels-like, humidity, today high/low and rain
probability, wind speed/direction, the next hours at 3-hour steps,
tomorrow, and sunrise/sunset. Open-Meteo data is cached 30 minutes
(`weather_cache2`).
