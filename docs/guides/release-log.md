# リリースの検証記録

版ごとに、対象のコミット、確かめたこと、確かめていないこと、添付、公開した URL を残す。手順の値は [release-profile.md](release-profile.md)。

## v2.2.0-beta.1（2026-12-16 公開、Pre-release）

- 版: versionCode 6、versionName 2.2.0-beta.1
- 主な変更（v2.1.0 から）: #1 の修正（本物の BouncyCastle をプロバイダの最後尾へ、sshj にプロバイダを名指しさせない、#27）。PR ごとの単体テスト CI と、キー変換・送受信の切り出しとテスト（#25、#26）。
- 確かめたこと（2026-12-16）:
  - 試しの署名ビルド（リリースのブランチ `dca4230`）: 署名証明書の SHA-256 `3e06e8b9d515f63be79ee71d6002d915167d2833ab7ee89921cad387ac3a4007`。v2.1.0 の app-release.apk（GitHub の digest と一致を確認）の証明書と同じ。`aapt dump badging` で applicationId・versionCode 6・versionName 2.2.0-beta.1。
  - エミュレータ（API 37）での上書き更新: v2.1.0 を入れてから `install -r` で更新でき、versionCode 5 → 6。強制停止して起動すると、アプリの起動時の端末の認証の画面が出た。このアプリのクラッシュの記録はなかった。
  - 単体テスト 122 件（PR #27 の CI と手元）、計装テスト 8 件（API 24・37、#27 の説明を参照）。
- 確かめていないこと: 実機での動作、更新後に保存済みの接続先が残っているか（v2.1.0 側に接続先を作っていない）。
- 最終のビルド: master の `dae7bbb`（#28 のマージ）。署名証明書の SHA-256 は上と同じ。applicationId・versionCode 6・versionName 2.2.0-beta.1 を `aapt dump badging` で確認。`8580875` バイトの app-release.apk、SHA-256 `ecb76b8adc1da60e172eb0ac7c546f012e661158851264544509176f3fbbc2d7`。
- 添付: app-release.apk の 1 つだけ。大きさと GitHub の digest が手元と一致。
- 公開: https://github.com/hi7-jp/ssh-term-proto/releases/tag/v2.2.0-beta.1 （draft=false、prerelease=true、タグは `dae7bbb`。Latest は v2.1.0 のまま）
