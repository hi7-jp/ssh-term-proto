# リリースプロファイル

`android-beta-release` スキルが読む、このプロジェクト固有の値。

| 項目 | 値 |
| --- | --- |
| アプリ名 | SshTerm Proto |
| applicationId | jp.hi7.sshtermproto |
| 開発リポジトリ | hi7-jp/ssh-term-proto |
| 配布先 | hi7-jp/ssh-term-proto の GitHub Releases（公開リポジトリ。Obtainium からの更新もここを見る） |
| タグ形式 | v{version} |
| 公開形式 | Pre-release（正式版にするときはユーザーが決める） |
| 版の定義 | app/build.gradle.kts の versionCode / versionName |
| 版ガード | 自動の仕組みはない。添付の前に、`aapt dump badging` で versionCode が直前の Release の APK より大きいことを確かめる。ベータから正式版に上げるときも versionCode は必ず 1 つ上げる（Obtainium は versionCode で更新を判断する） |
| アプリソース | app/src/main と app/build.gradle.kts |
| パッケージ処理 | ローカル（Windows）で `./gradlew assembleRelease`。署名の値は、リポジトリの外の鍵フォルダにある `creds.env` をビルドのプロセスにだけ読み込む（値は表示しない・ログに残さない）。鍵は同じフォルダの `release.keystore`。出力が `app-release-unsigned.apk` だったら、署名の値の読み込み漏れなので、そこで止める |
| ワークフロー | なし（`.github/workflows/release.yml` は無料枠の都合で手動実行のみにしてあり、使わない） |
| 配布用の出力先 | app/build/outputs/apk/release/ |
| 内部記録の出力先 | リポジトリの外の鍵フォルダの `releases/v{version}/` |
| 添付ファイル | app-release.apk（今までの版と同じ名前） |
| 署名証明書の照合元 | 直前の版の Release に添付された app-release.apk の署名証明書（SHA-256、`apksigner verify --print-certs`） |
| GitHub CLI | PATH 上の gh（ローカルの Windows でも PATH から使える） |
| 検証記録 | docs/guides/release-log.md |
| 進捗文書 | なし（作業の記録は vault の ssh-term-proto ノート） |
| 版ごとに更新する文書 | なし（Release の本文に版名と主な変更を書く） |
| 公開後に同期する文書 | docs/guides/release-log.md |
| ブランチ・PRの規約 | コードの変更は PR にし、外部の別モデルのレビューのあと、ユーザーの OK でマージする（マージコミット）。文書だけの変更は PR なしで master に入れてよい |
| AVD・実機の規約 | スキルの既定に従う。計装テストは `app/src/androidTest` を手で実行する |

## 補足

- 鍵フォルダの実際の場所は、リポジトリには書かない（vault の ssh-term-proto ノートにある）。
- `creds.env` の中身（パスワード）は読まない・表示しない・外部モデルに渡さない。`ANDROID_KEYSTORE_PATH` は鍵の今の置き場所で上書きしてよい。
- 鍵を変えると、入っているアプリを上書き更新できなくなる。直前の版と証明書が一致しなければ公開しない。
- Pre-release は GitHub の「Latest」にならず、Obtainium も既定では取りに行かない。ベータを受け取るには、Obtainium のアプリ設定でプレリリースを含める必要がある（README に書いてある）。
