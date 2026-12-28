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
