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
