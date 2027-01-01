# Following upstream updates

This fork tracks [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse).
The fork differences are kept as a small set of commits on the
`spot-round-ui` branch so upstream changes can be merged in.

## Remotes

- `origin` — upstream (`https://github.com/nuitsjp/echo-muse.git`)
- `spot` — this fork (`git@github.com:HiReso-nantoka/echo-muse-spot.git`)

## Sync procedure

```sh
git fetch origin
git checkout spot-round-ui
git merge origin/main
# resolve conflicts, build, verify on device
git push spot spot-round-ui
```

Merge (not rebase) is preferred once the branch is published, so the
published history is not rewritten. Before merging, check what changed
upstream with `git log --oneline spot-round-ui..origin/main`.

## Conflict-prone areas

- `app/src/main/java/jp/nuits/echomuse/ui/MainActivity.kt` — the round
  layout branches (`isRound`, `r(landscape, round)`) touch the same
  coordinates upstream edits for the 960x480 layout.
- `app/src/main/java/jp/nuits/echomuse/service/EchoMuseService.kt` —
  two-account profile switching and the longer silence timeout.
- `app/build.gradle.kts` — version bumps and the muse-gadget SDK version.
- `README.md` — intentionally trimmed to fork differences; keep upstream
  setup documentation out and link to upstream instead.
- String resources (`values/strings.xml`, `values-ja/strings.xml`) —
  fork-only strings for account switching and updates.

After a sync, bump the fork version, build a release APK with the fixed
signing key, and publish it via GitHub Releases with its SHA-256 so the
in-app updater can pick it up.

## 2027-01-02 merge: upstream v0.2.0 (2b7d5f1) -> fork 0.2.4-beta.13

11 conflicts. Decisions worth remembering for the next sync:

- Fork `MainActivity` (round 480 standby/call/setup/settings, notify
  ring/card, sky/weather/pages, space settings, profile switch, updater)
  stays the UI. Upstream's split views (`SettingsView`, `CallView`,
  `TokenEntryView`, `StageView`, `TurnOrb`, `Design`) are compiled but
  not shown; `VoiceFlow` (custom-wake enrollment / naming) IS shown,
  scaled 0.5 on the round panel because it is a 960x480 design.
  A native round settings/enrollment UI is future work; upstream
  settings-only features (voice list edit/delete, wake test chart,
  fine threshold +/-) are reachable only via `wakeword.*` commands
  until then. Fork settings gained custom-wake choice/add-voice and
  call-limit rows.
- Silence timeouts now use SDK `CallSilenceConfig` (20/45/90s);
  the reflection `SilenceTimeoutExtender` was deleted. Overall limit
  is upstream `callLimitMinutes` with fork default 10 (600s).
  Connect stays 45s x3, watchdog grace unchanged.
- Software mic mute zeroes frames in the new `AudioCaptureLoop`
  (standard + custom wake, capture/test, call input).
- `EchoMuseUiState` lives in its own file upstream; fork fields
  (softwareMicMuted, work/notify, profile, space) were added there.
- Guide text must stay <= 4096 bytes (`DeviceDescription`); fork
  command lines were trimmed to fit the wakeword section.
- Manual build inventory updated in `docs/manual-build-dependencies.md`
  (SDK v0.5.1, custom-wake v0.2.4, ONNX Runtime 1.24.3, wake assets).
