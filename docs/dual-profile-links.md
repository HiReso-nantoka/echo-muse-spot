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
