# Camera operation check

Operation check only — not a camera feature. Added so the behaviour on
the current OS (camera not exposed) and on a future camera-capable OS
can be compared before any real camera use is designed.

## Privacy contract

- Nothing opens the camera automatically, at boot, or on a schedule.
- The open/frame test runs only from an explicit on-device tap:
  Settings → カメラ確認 / Camera check → チェック開始 / Start check.
- While it runs the dialog shows `● カメラ確認中…` / `● Checking camera…`.
- One YUV frame is received into memory and discarded. It is never
  saved, displayed, or sent anywhere.
- The paired-Muse command cannot start capture (below).

## On-device behaviour

The dialog first shows metadata (cameras found, permission). Tapping
Start then reports exactly one of:

| State | Message (ja) | Meaning |
|---|---|---|
| `no_camera` | カメラが見つかりません（0台）。今のOSではカメラが見えていないため、この表示が正常です。カメラ対応のOSにした後、もう一度確認してください。 | Expected on the current v0.3 OS |
| `permission_needed` | カメラの権限が未許可です。許可してから、もう一度確認してください。 | Camera exists; grant CAMERA, retry |
| `frame_ok` | カメラは動作しました。W×H のフレームを1枚受け取り、破棄しました。 | Pipeline works end to end |
| `open_failed` | カメラは見つかりましたが、開けませんでした。詳細: … | HAL/session/capture error, detail shown |
| `timeout` | カメラは見つかりましたが、時間内にフレームが来ませんでした。 | No frame within 6 s |

If permission is missing and a camera exists, Start first requests the
CAMERA permission and shows the `permission_needed` message; tap Start
again after granting.

## Command: `camera.check`

Paired owner only. Metadata only — never opens the camera.

```json
{ "state": "no_camera", "camera_count": 0, "camera_ids": [],
  "permission_granted": false, "feature_declared": false,
  "lens_facing": [], "max_preview_size": null, "error": null,
  "open_test": "on_device_tap_only" }
```

`open_test: true` adds `"open_test_result": "needs_on_device_tap"` and
an explanatory message; it does not open anything.

## Notes

- Manifest: `CAMERA` permission, `android.hardware.camera.any`
  `required=false` (the app must still install where no camera exists).
- Settings row id `camera` (Space `settingsOrder` can reorder/hide it).
- Test frame size: smallest YUV size at/above 640×480, else smallest.
- Real camera use (consultation photos, gestures) is a separate design
  step; this check deliberately cannot feed it.
