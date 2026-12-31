#!/usr/bin/env python3
"""Turn an Echo Muse設定 Space `getsettings` result into the payload for
the Echo Spot `settings.apply_space` device command.

Usage:
    space-settings-payload.py [getsettings.json] > payload.json
    cat getsettings.json | space-settings-payload.py > payload.json

The transformation is deliberately minimal: keep `revision`, `updatedAt`
and the `settings` object exactly as the Space returned them, and strip
`defaults` (the device never needs it). See docs/space-settings-sync.md.
"""
import json
import sys


def transform(data):
    if not isinstance(data, dict):
        raise ValueError("input must be a JSON object")
    settings = data.get("settings")
    if not isinstance(settings, dict):
        raise ValueError("input has no 'settings' object")
    revision = data.get("revision", settings.get("revision"))
    if not isinstance(revision, int) or revision < 0:
        raise ValueError("input has no valid integer 'revision'")
    payload = {"revision": revision, "settings": settings}
    updated_at = data.get("updatedAt") or data.get("updated_at")
    if isinstance(updated_at, str) and updated_at:
        payload["updatedAt"] = updated_at
    return payload


def main(argv):
    if len(argv) > 2:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        if len(argv) == 2:
            with open(argv[1], encoding="utf-8") as fh:
                data = json.load(fh)
        else:
            data = json.load(sys.stdin)
        payload = transform(data)
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    json.dump(payload, sys.stdout, ensure_ascii=False)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
