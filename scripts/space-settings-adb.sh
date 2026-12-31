#!/bin/sh
# Manual Space-settings import/state over adb (local fallback).
# The receiver requires android.permission.DUMP, so only adb shell / system
# callers can use it. See docs/space-settings-sync.md.
#
# Usage:
#   space-settings-adb.sh state
#   space-settings-adb.sh apply <payload.json> [--force]
# payload.json is a settings.apply_space payload ({revision, updatedAt,
# settings}); produce one from a Space getsettings result with
# scripts/space-settings-payload.py. --force applies even when the revision
# is not newer than the one on the device.
set -eu

COMPONENT="jp.nuits.echomuse/.service.AdminCommandReceiver"

case "${1:-}" in
  state)
    adb shell am broadcast -a jp.nuits.echomuse.GET_SPACE_STATE -n "$COMPONENT"
    ;;
  apply)
    file="${2:?usage: space-settings-adb.sh apply <payload.json> [--force]}"
    force=false
    [ "${3:-}" = "--force" ] && force=true
    # Base64 avoids shell-quoting the JSON. GNU base64 -w0, else tr -d.
    encoded=$(base64 -w0 "$file" 2>/dev/null || base64 "$file" | tr -d '\n')
    adb shell am broadcast -a jp.nuits.echomuse.APPLY_SETTINGS -n "$COMPONENT" \
      --es json_base64 "$encoded" --ez force "$force"
    ;;
  *)
    echo "usage: $0 state | apply <payload.json> [--force]" >&2
    exit 2
    ;;
esac
