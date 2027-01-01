#!/usr/bin/env python3
"""Turn an Echo Muse設定 Space `getsettings` result into the payload for
the Echo Spot `settings.apply_space` device command.

Usage:
    space-settings-payload.py [--resolved-home-query CITY] [getsettings.json] > payload.json
    cat getsettings.json | space-settings-payload.py > payload.json

Keep `revision`, `updatedAt`, and `settings`, stripping `defaults`.
Weather locations are categories (`home` / `other`): a home entry stores no
address in the Space. Muse resolves the actual home place privately while
syncing and passes it with --resolved-home-query; it is injected as
`resolvedQuery` into this payload only and never written back to the Space.
Any stored home query/address/coordinates are removed. See
docs/space-settings-sync.md.
"""
import json
import sys


def transform(data, resolved_home_query=None):
    if not isinstance(data, dict):
        raise ValueError("input must be a JSON object")
    settings = data.get("settings")
    if not isinstance(settings, dict):
        raise ValueError("input has no 'settings' object")
    revision = data.get("revision", settings.get("revision"))
    if not isinstance(revision, int) or revision < 0:
        raise ValueError("input has no valid integer 'revision'")
    weather = settings.get("weather")
    if isinstance(weather, dict) and isinstance(weather.get("locations"), list):
        for location in weather["locations"]:
            if not isinstance(location, dict):
                continue
            kind = str(location.get("kind", "")).strip().lower()
            if kind in ("custom", "current"):
                location["kind"] = "other"
            elif kind == "home" or location.get("id") == "home":
                location["kind"] = "home"
                for key in ("query", "city", "place", "address", "lat", "lon",
                            "latitude", "longitude", "lng"):
                    location.pop(key, None)
                if resolved_home_query:
                    location["resolvedQuery"] = resolved_home_query
    payload = {"revision": revision, "settings": settings}
    updated_at = data.get("updatedAt") or data.get("updated_at")
    if isinstance(updated_at, str) and updated_at:
        payload["updatedAt"] = updated_at
    return payload


def main(argv):
    try:
        args = argv[1:]
        resolved_home_query = None
        if args[:1] == ["--resolved-home-query"]:
            if len(args) < 2 or not args[1].strip():
                raise ValueError("--resolved-home-query needs a city")
            resolved_home_query = args[1].strip()
            args = args[2:]
        if len(args) > 1:
            raise ValueError("too many arguments")
        if args:
            with open(args[0], encoding="utf-8") as fh:
                data = json.load(fh)
        else:
            data = json.load(sys.stdin)
        payload = transform(data, resolved_home_query)
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    json.dump(payload, sys.stdout, ensure_ascii=False)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
