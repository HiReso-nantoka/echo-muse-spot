# Echo Muse for Echo Spot

[English](README.md) | [日本語](README.ja.md)

> **Echo Spot (rook) 向け非公式フォークです。** 本リポジトリは
> [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse)
> （Echo Show 5 向け）を、LineageOS 18.1 を搭載した第1世代
> Amazon Echo Spot（`rook`、480x480 丸型ディスプレイ）向けに
> 適応した非公式フォークです。本家プロジェクト、Meta、Amazon
> のいずれとも関係ありません。端末側の準備（この ROM で BLE
> ペアリングに必要な Bluetooth UART スリープの1バイトパッチを
> 含む）は [docs/echo-spot-rook.md](docs/echo-spot-rook.md)
> を参照してください。
>
> 本家からの変更点：
>
> - 待受・通話・セットアップ・設定画面の 480x480 丸画面レイアウト
>   （960x480 横長レイアウトは変更なし）
> - 2アカウントのプロファイル切替（A/B の認証情報ストア。
>   待受画面のピルを長押しで切替）
> - 通話の無音タイムアウトを延長（本家の既定値の約2倍）
> - 漢字の字形を正しく出すため日本語ロケールを強制
>   （設定で English への切替も可能）
> - 待受時計は Asia/Tokyo 固定。丸画面では照度表示と
>   待受画面の自動減光に対応
> - 本リポジトリの GitHub Releases に対するアプリ内アップデート確認
>   （インストール前に SHA-256 と署名証明書を検証）。
>   正式版／プレリリースのチャンネル設定あり
> - 待受画面の横スワイプで天気ページへ切替（実データは今後）
> - Space設定同期：Echo Muse設定 Spaceで編集した待受レイアウト／ページ／
>   アラーム表示を、ペアリング済みMuse経由で受け取りその場で反映
>   （[docs/space-settings-sync.md](docs/space-settings-sync.md)）
>
> 現在のフォーク版：0.2.4-beta.13（本家 v0.2.0 / muse-gadget SDK v0.5.1 / echo-muse-custom-wake v0.2.4 ベース）。
>
> ビルド済み APK は本リポジトリの GitHub Releases で配布します。
> 既存インストールを上書き更新できるのは同じ鍵で署名された APK
> のみです。各リリースに添付された SHA-256 を確認してください。
>
> **更新チャンネル：** アプリ内アップデートは既定で正式版
> チャンネルを見ます。設定でチャンネルを「β含む」に切り替えると
> プレリリース版も更新候補になります。プレリリースは公開テスト版
> であり、**安定版ではありません**。不具合や未完成の機能を含む
> 場合があり、無保証で現状のまま提供されます。利用は自己責任で
> お願いします。日常利用には正式版チャンネルをおすすめします。
>
> 本家クレジット：echo-muse by Atsushi Nakamura（MIT。
> [LICENSE](LICENSE) と
> [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照）。

本リポジトリは上記のフォーク差分を公開するためのものです。
インストール、初回セットアップ、ペアリング、一般的な使い方は
本家プロジェクトを参照してください：

- [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse) — ソースと README
- [Echo Muse](https://echo-muse.dev/en/) · [Dev Notes & AI Prompts](https://echo-muse.dev/en/notes)

Echo Spot (rook) 固有の注意点（LineageOS 18.1 rook v0.3 で BLE
ペアリングに必要な Bluetooth パッチを含む）は
[docs/echo-spot-rook.md](docs/echo-spot-rook.md) にあります。
本家更新への追従方法は
[docs/upstream-sync.md](docs/upstream-sync.md) に記載しています。

## ライセンス

本リポジトリのコードは [MIT License](LICENSE) で公開されています。
[`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android)
経由で含まれるネイティブライブラリやその他の依存関係の著作権表示・
ライセンス条件は [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
を参照してください。
