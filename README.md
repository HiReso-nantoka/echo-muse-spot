# Echo Muse for Echo Spot

[English](README.md) | [日本語](README.ja.md)

> **Unofficial fork for Echo Spot (rook).** This repository is an
> unofficial fork of [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse)
> (Echo Show 5) adapted for the first-generation Amazon Echo Spot
> (`rook`, 480x480 round display) running LineageOS 18.1. It is not
> affiliated with the upstream project, Meta, or Amazon. See
> [docs/echo-spot-rook.md](docs/echo-spot-rook.md) for device preparation
> notes (including the Bluetooth UART-sleep one-byte patch that BLE
> pairing on this ROM requires).
>
> Fork changes relative to upstream:
>
> - Round 480x480 layout for standby, call, setup, and settings screens
>   (the 960x480 landscape layout is unchanged)
> - Two-account profile switching (A/B credential stores; long-press the
>   standby pill to switch)
> - Longer call timeouts (silence 20/45/90s, overall 600s, connect 45s x3; see beta.12 notes)
- Notify ring/card with snooze, software mic mute, sky background, weather page, work-status avatar
> - Japanese locale forced for correct kanji glyph forms
> - Standby clock pinned to Asia/Tokyo; ambient-light readout and
>   standby auto-dim on the round panel
> - In-app update check against this repository's GitHub Releases
>   (SHA-256 and signing-certificate verification before install),
>   with a stable / prerelease channel setting
> - Space settings sync: standby layout/pages/alarm badge authored in the
>   Echo Muse設定 Space are pushed by the paired Muse and applied in place
>   (see [docs/space-settings-sync.md](docs/space-settings-sync.md))
>
> Current fork release: 0.2.4-beta.13 (based on upstream v0.2.0, muse-gadget SDK v0.5.1, echo-muse-custom-wake v0.2.4).
>
> Prebuilt APKs for this fork are distributed via this repository's
> GitHub Releases. An APK can only update an existing install when it is
> signed with the same key; check the SHA-256 published with each
> release.
>
> **Update channels:** the in-app updater follows the stable channel by
> default. Switching the channel in Settings to "+Beta" also offers
> prerelease builds. Prereleases are public test builds: they are **not
> stable**, may contain bugs or unfinished features, and are provided
> as-is without warranty. Use them at your own risk; the stable channel
> is recommended for everyday use.
>
> Upstream credit: echo-muse by Atsushi Nakamura (MIT, see
> [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).

This repository exists to publish the fork differences above. For
installation, first-time setup, pairing, and general usage, please refer
to the upstream project:

- [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse) — source and README
- [Echo Muse](https://echo-muse.dev/en/) · [Dev Notes & AI Prompts](https://echo-muse.dev/en/notes)

Device-specific notes for the Echo Spot (rook), including the Bluetooth
patch required for BLE pairing on LineageOS 18.1 rook v0.3, are in
[docs/echo-spot-rook.md](docs/echo-spot-rook.md). How this fork follows
upstream updates is described in
[docs/upstream-sync.md](docs/upstream-sync.md).

## License

The code in this repository is released under the [MIT License](LICENSE). For copyright notices and license terms covering the native libraries included via [`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) and other dependencies, see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
