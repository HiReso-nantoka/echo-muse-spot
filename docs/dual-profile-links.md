# Dual profile links (beta.18)

Both account profiles (A/B) keep their own control link and prewarmed
voice transport connected. Each profile has its own store, identity,
pairing, command slots, avatar cache, chat targets and display snapshot
(name, avatar, chats, pinned card, work/notify status).

Switching profiles (standby long-press, settings, or wake-word routing)
only swaps which snapshot/language/avatar/chat is shown. It does not
disconnect the other Muse, so no waiting/reconnecting banner appears
when the target link is warm.

Command routing while a profile is hidden:

- Allowed (stored in that profile, shown on switch): `chat.*`,
  `status.set_work`, `status.set_notify`, `status.get_notify`,
  `display.card`, `settings.get_space_state`, `settings.apply_space`,
  `echomuse.health`, `camera.check`.
- Refused with `inactive_profile`: `sound.play`, volume/brightness,
  media controls, wake-word settings and `name.set` — the speaker,
  display and microphone belong to the shown profile.

Token rotation, avatar sync, network-recovery restart and end-call
retries run per profile. Unpairing or auth rejection in one profile
does not disturb the other.

## beta.19 reconnect hardening

After beta.18 both profiles could sit at "waiting to connect" with Wi-Fi
up. The watchdog only watched the displayed profile, waited 5 minutes,
then restarted both loops (kicking a healthy profile too), and runtime
status strings were read through the application context (OS locale,
en-US on rook) instead of the active profile's language.

beta.19: per-profile liveness (75s disconnected while online restarts
only that profile, throttled to 90s), the reconnect action restarts
every stale paired profile, profile B's first loop is staggered 2.5s,
voice prewarm is kept only for the displayed profile (both control
links stay up; the hidden profile warms on switch), a restarted loop's
old session can no longer register or evict its replacement, and
runtime strings resolve through the active profile's language.
