# LED通知（承認カード・重要内容の点滅）

- 作成: 2027-01-01
- 希望: 重要な内容や承認カードが出ているときにLEDを点滅させる。
- 結論: 物理LEDは現行ROMではアプリから駆動できないため、まず画面周囲リングの
  点滅（`status.set_notify`）を実装した。物理LEDは実機の読み取り確認後に
  root常駐サービス方式で同じパターンを出す設計。

## ハードウェア事実（ROM zipのboot.img解析、2027-01-01）

`lineage-18.1-20251108-UNOFFICIAL-rook.zip` の `boot.img`（kernel + DTB×2）を
解析した結果:

- LEDノードは `/soc/led@6`（`compatible = "mediatek,lcd-backlight"`）のみ。
  赤ミュートLEDも青/シアンのリングLEDもDTBにノードが無い。Echo Spot 1st gen
  にはライトリング自体が無く、物理LEDは赤ミュートLEDのみとみられる。
  実機 `/sys/class/leds` が `lcd-backlight` のみであることと一致する。
- `/amz_privacy` ノードが両DTBにある:
  - DTB1（hw_latch=1）: `gpios = <&gpio 33 1>`,
    `public_hw_st-gpio = <&gpio 138 1>`, `mute-gpio = <&gpio 87 1>`,
    `cam_pw_gate-gpio = <&gpio 141 1>`
  - DTB2（hw_latch=0）: `gpios = <&gpio 87 1>`（GPIO87、active low）
  - どちらのDTBが実機で使われているかは未確認（hw_latchの有無で副作用が変わる）。
- カーネル（4.9）には `amazon-gating` ドライバが入っている
  （`gating_probe`, `__gating_state`, sysfsグループ作成、入力イベント送信、
  "Privacy notification failed" 等の文字列を確認）。従来メモの「4.9にprivacy
  ドライバが無い」は誤りで、ドライバ自体は存在する。ただしDTBの
  `amz_privacy` ノードに `compatible` が無いため、probeが実際に走っているかは
  実機確認が必要。
- lights HAL経由の通知LEDは、DTBにLEDノードが無い時点でほぼ期待できない
  （`dumpsys lights` で最終確認）。

## 実機の読み取り確認コマンド（書き込みなし）

PowerShell、`$adb` 設定済みの前提。シリアル等が出る行は共有時に伏せる。

```powershell
& $adb shell ls /sys/class/leds
& $adb shell dumpsys lights
& $adb shell "service list | grep -i light"
& $adb shell ls /sys/bus/platform/devices
& $adb shell "ls /sys/bus/platform/drivers | grep -i -E 'gating|privacy'"
& $adb shell ls /sys/class/gpio
& $adb shell "cat /proc/cmdline"
& $adb shell "dmesg | grep -i -E 'gating|privacy' "   # 要rootの場合あり
```

見るポイント:

1. `amazon-gating` が platform drivers にあり、デバイスが bind されているか
   （`/sys/bus/platform/drivers/amazon-gating/` 配下にデバイスリンクがあるか）。
2. bind されていれば、そのデバイスディレクトリ配下の sysfs ファイル名一覧
   （`ls` のみ。未知ファイルは読まない。Dot系で `power_button_state` 読み取り
   によるカーネルクラッシュ報告があるため、`state` 以外は読まない）。
3. `/sys/class/gpio` に gpio87 / gpio33 が export 済みか（ドライバが claim
   していれば export は失敗するはずで、それ自体が手がかり）。

## 物理LEDを駆動する場合の設計（未実施）

- GPIO87（mute-gpio）はマイク/カメラのゲーティング線と推定され、駆動すると
  赤LED点灯と同時にマイクが切れる可能性がある。ユーザー決定（2027-01-01）:
  マイクを使いたいので、物理点滅は一定期間だけにし、通話中は絶対に
  ミュートしない。下記「物理LEDポリシー」のとおり実装した。
- アプリ内から root 実行はさせない。root常駐の小さなサービスが
  ローカルソケット/ファイルで状態を受け取り、GPIOを駆動する方式が本線
  （2026-12-27調査の結論どおり）。
- 駆動テストは読み取り確認の後、ユーザーが実機で1回ずつ値を反転し、
  LED・マイク・カメラの変化を記録してから。未知GPIOの駆動は自動化しない。

## アプリ側実装（beta.9作業ツリー）

- 新コマンド `status.set_notify {level, text?, ttl_seconds?}`
  （ペアリング済み所有者のみ）。
  - `card`: 琥珀色ダブル点滅（2秒周期、承認カード・判断待ち）
  - `important`: 赤のゆっくり点滅（1.6秒周期、重要内容）
  - `info`: シアンの緩やかな脈動（通常の知らせ）
  - `clear`: 消灯。TTL既定30分・最大24時間で自動消灯。
  - `text` は待受の通知行に表示（切断表示が最優先、次に通知、次に作業テキスト）。
- ミュート中は赤の常時点灯（暗め）が通知より優先（純正LEDの本来の意味を守る）。
  通話中・エラー表示中はそちらのリングが優先。
- 夜間減光時はリングも暗くなる（既存 dimFactor）。
- 抽象化: `LedController` / `LedPattern` / `LedPatternPolicy`
  （`service/NotifyStatus.kt`）。現在は画面リング（PerimeterFrameView）が
  実装。物理LEDバックエンドは同じパターン列挙で差し替え可能。
- Muse側の運用: カード待ち・判断待ちが発生したら `level:"card"`、
  ユーザーが対応したら `level:"clear"`。重要結果は `important`。

## タップできる通知カード（beta.9作業ツリー、2027-01-01追加）

希望: カードが出ていることが分かり、Echo上で押せるようにしたい。
その間は話しかけないので、物理LED点滅でマイクが切れてもよい。

- `status.set_notify` に `card_id` / `title`（60字）/ `body`（300字）/
  `actions`（`[{id,label}]` のJSON文字列、最大3件）を追加。待受に
  カードパネル（タイトル・本文・ボタン列）を表示する。actions省略時は
  「確認した」「あとで」。
- ボタンタップで結果を記録しカードを消す。Muse側は
  `status.get_notify` で `last_result {card_id, action_id, at_wall_ms}`
  を読み戻す（永続化済み、再起動後も保持）。
- 制限: Echo上のタップは「選択の記録」であって、Museプラットフォームの
  承認カード自体は押せない（SDKに承認APIが無い）。承認カード待ちの間
  エージェント側もブロックされるため、結果取得は別巡回（cron等）か
  次ターンで行う。Muse側が自前で出す判断カードなら、待ちながら
  `status.get_notify` をポーリングして結果で分岐できる。
- 運用例（承認カード）: `level:"card"`, `title:"承認カード待ち"`,
  `body:"<内容>。PC/スマホで押してください"`,
  `actions:[{"id":"ack","label":"確認した"}]`。ユーザーが対応したら
  Muse側が `level:"clear"`。

## 物理LED段階テスト計画（未実施・書き込みはユーザー実機のみ）

前提（ユーザー決定 2027-01-01、修正済み）: マイクを使いたいので物理点滅は
一定期間だけ（既定2分・最大5分）、通話中はミュートしない。表示メッセージを
タップしたら数分スヌーズして、その間マイクが使えること。

1. 読み取り確認（上記コマンド）: amazon-gating の bind 有無、sysfs
   ファイル名一覧、`state` の読み取り可否、gpio87/33 export 状態。
   ここで bind されていなければ物理LEDは諦め画面リングを正とする。
2. bind されている場合のみ、`state` の現在値を記録した上で、ユーザーが
   実機で1回だけ値を反転し、赤LED・マイク（録音/ウェイクワード）・
   カメラの変化と、元に戻せることを記録する。未知ファイルは読まない・
   書かない。自動化しない。
3. LEDが点き、戻せることが確認できたら、root常駐の小サービスが
   ローカルソケットで `LedPattern` を受け取り点滅させる試作へ。
   アプリ内 root 実行はしない。点滅中はソフトウェアミュート表示と
   連動させ、「マイクOFF」であることを画面にも出す。
4. ROM更新で sysfs 構成が変わり得るため、更新後は1から再確認。

## 残作業

1. 実機読み取り確認（上記コマンド）で amazon-gating の bind 状態を確認。
2. bind されていれば sysfs の `state` 読み取り可否を確認（書き込みは別途判断）。
3. 物理LED駆動テストはユーザー実機で段階的に。成功すれば root常駐サービス試作。

## 物理LEDポリシー（beta.9作業ツリー、2027-01-01追加）

`PhysicalLedPolicy`（`service/NotifyStatus.kt`）が画面リングと物理LEDの
両方の描画判断を返す。物理バックエンド（root常駐サービス）が入っても
この判断に従うこと。

- 物理点滅の時間枠: `physical_led_seconds`（既定120秒・最大300秒、0で
  画面のみ）。通知TTLより長くはならない。枠が閉じたらマイク/LEDは
  自動復帰し、画面リングとカードだけがTTLまで続く。
- 抑制（物理のみ、画面は継続）: 通話中（`CALL`）、ウェイクワード検出が
  聞き取り中（`WAKE_LISTENING`）、ユーザーが自分でミュート中
  （`MIC_MUTED`）。`info` は物理LEDを駆動しない。
  なおウェイクワード有効時は待受で検出が常時動くため、物理点滅は
  実質「ウェイク待ちでないとき」だけになる（マイク優先の帰結）。
- タップでスヌーズ: 表示中の通知メッセージ行、またはカードのボタン以外を
  タップすると10分間、メッセージ・カード・画面リング・物理LEDがすべて
  消え、マイクが使える。物理点滅の枠はその時点で終了し再開しない
  （復帰後は画面のみ）。TTLが残っていれば10分後に再表示される。
  カードのボタンタップと `level:"clear"` は従来どおり即時終了。
- `status.set_notify` / `status.get_notify` の応答に
  `physical_led_expires_at_wall_ms` / `physical_led_active` /
  `physical_led_pause`（理由）/ `snoozed_until_wall_ms`（getのみ）を含む。

## 点滅時間の短縮（2027-01-01）

承認カードの期限（30分）に合わせて画面リングが30分点滅し続けないよう、
点滅は**最初の2分だけ**にした。その後は暗い常時点灯（バッジ表示）になり、
5分ごとに10秒だけ再点滅して思い出させる。TTL・clear・タップで10分
スヌーズは従来どおり。物理LEDの時間枠（既定120秒・最大300秒）も従来どおりで、
画面・物理とも長時間光り続けない。

## メール受領とカード（運用メモ）

受領だけのメール返信は、送信時に承認カードが出て作業が止まる・Echoが
光る原因になる。受領・完了の連絡はメールでなく**接続（Museネットワーク）
経由**で行い、メールは判断・期限・失敗など必要な場合だけに絞る。
同じ内容を両経路へ重複送信しない（共同調査の試行時を除く）。

## 解決／未解決と明るさ（2027-01-01）

- **解決したら即消灯**: カード対応後に Muse 側が `level:"clear"` を送ると
  状態が即座に消え、画面リング・カード・物理LED枠とも止まる。Echo上の
  カードボタンタップも即終了。
- **未解決の間は点滅状態を維持**: 最初の2分は点滅、その後は暗い常時点灯
  バッジ＋5分ごとに10秒再点滅。TTL（既定30分）か clear まで未解決表示は
  消えない。タップの10分スヌーズは一時停止で、未解決なら戻る。
  `status.get_notify` の `blink_phase` で現在の位相を確認できる。
- **明るさ**: 画面リングはアルファ制御できるので、点滅の縁をフェードさせ、
  バッジは暗く（夜間減光時はさらに暗く）した。物理LEDは GPIO87 の
  ゲーティング線と推定され、DTBにLEDノードもPWMノードも無いため
  **二値（点く／消える）のみ**が前提。ソフトウェアPWMで見かけの明るさを
  下げることは、マイクゲートを高速で切り替えることになり危険なのでしない。
  物理側の明るさ調整は点灯時間の割合（点滅パターン）で表現する。
  実機で `amazon-gating` の sysfs に明るさ相当の項目が見つかれば再検討する。
