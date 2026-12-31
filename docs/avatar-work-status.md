# Avatar working state + work-status display (2027-01-01)

Status: implemented in v0.2.4-beta.8 (`status.set_work`, standby
working-clip switching, scrolling work text, per-profile persistence
with TTL). The investigation below is kept as background.

## What already exists

- Avatar assets are already synced by `AvatarSync` (muse-gadget-android)
  per account profile, including `idleClip`, `workingClip`, and
  `wakingClip` in `AvatarAssets`. No new asset download is needed for a
  "working" avatar on standby.
- The call screen already switches clips by phase:
  `CallPhase.THINKING -> assets.workingClip`, connecting/waking ->
  `wakingClip`, otherwise `idleClip` (`MainActivity.renderCall`).
- The standby screen always shows `idleClip`
  (`showClip(standbyAvatarVideo, st.avatarAssets.idleClip, ...)`),
  regardless of any work happening on the Muse side. That is the gap
  the user noticed: the browser shows the working avatar, Echo does not.
- The only working signal in the SDK today is
  `VoiceCallEvent.WorkingChanged`, and `CallCoordinator` ignores it
  unless a call is active (`callPhase != IDLE`). There is no SDK event
  for "Muse is working in a chat / background task" outside a call, and
  no status-text channel. So the app cannot learn this by itself; the
  Muse side must push it, like `display.card` already does for a pinned
  note.
- `display.card` pins up to 200 chars into `pinnedNotice`, rendered on
  standby as a single line with end-ellipsis on the round panel
  (`pinnedNoticeView`, x90-390/y366-386). Long work descriptions are
  truncated silently today.

## Implementation

New device command `status.set_work` (paired owner only, same guard as
`display.card` / `settings.apply_space`):

```json
{ "working": true, "text": "Echoの設定同期を実装中", "ttl_seconds": 900 }
{ "working": false }
```

- `working` (boolean, required), `text` (string, optional, sanitized
  like `display.card`, cap 200 chars), `ttl_seconds` (optional,
  default 900, max 3600) so a crashed/forgotten push cannot leave the
  working avatar on forever.
- State: add `workStatus: WorkStatus?` (working, text, expiresAtElapsedMs)
  to `EchoMuseUiState`; clear on account switch / unpair, same as
  `pinnedNotice`. Persist in SharedPreferences per profile so a reboot
  during long work restores it until TTL expiry; drop if expired.
- Standby render: if `workStatus.working` and not expired, show
  `workingClip` (fallback `idleClip`, then still image) instead of
  `idleClip`; call screen behavior unchanged (call phase wins).
- Status text: reuse the pinned-notice line but make it readable:
  - short text (fits one line): static, centered, as today;
  - long text: marquee/auto-scroll horizontally within the round-safe
    chord (x90-390), slow (~30 px/s), pause at both ends, loop while
    working; stop scrolling in night-dim mode (show truncated static).
  - Work text takes precedence over `pinnedNotice`; link-status text
    still shows when disconnected (connectivity is more important).
- Expiry: a 30 s ticker in the service (or check on each render) clears
  expired status back to idle + pinned notice.
- Register the command in `commandsFor` with a description telling the
  Muse side to push `working:true` with a short Japanese/English work
  summary when starting long background work, update the text on phase
  changes, and push `working:false` when done. Mention it in
  `device.guide` text and `docs/muse-protocol-scope.md`.
- Tests: command guard (unpaired rejected), TTL expiry, text sanitize/
  cap, standby clip selection (working vs idle vs call override),
  marquee only when text overflows.

## Muse-side usage

- On starting a long task/subagent: `status.set_work {working:true,
  text:"<short summary>"}`; refresh text/TTL on major phase changes;
  on completion: `status.set_work {working:false}` (or let TTL lapse).

