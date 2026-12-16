# PR0 技術検証: Android Keystore の鍵で sshj の公開鍵認証が通るか

- 実施日: 2026-12-16
- 計画: `docs/overhaul-plan.md` §6「PR0: 技術検証（Keystore と sshj）」、§4.2、D1
- 検証用のコード: 残していない（計画書のとおり、検証が終わったら捨てる）。使ったのは計装テスト `KeystoreSpikeTest` と、PC 上で動かした検証用の SSH サーバー `SpikeMinaServer`（Apache MINA SSHD）の 2 つ。作り直すときの要点は §7 に書く。
- 使ったライブラリ: sshj 0.38.0、BouncyCastle（bcprov-jdk18on）1.78.1。アプリの今の依存と同じ。

## 結論（先に）

1. **D1 は A（Keystore で生成）のままでよい。** 手順 2（プロバイダを名指しさせない）は API 24・26・37 のすべてで成功した。B（暗号化ファイル）へ切り替える理由はない。ただし根拠は、ソフトウェア実装の Keystore を持つエミュレータ 3 環境と、検証用サーバー（MINA SSHD）でのログインに限られる。TEE・StrongBox（実機）と OpenSSH は §6 のとおり未確認。
2. **PR3 の方式は「BC を最後尾に足し直す（2 行）＋ sshj の `SecurityUtils` の設定（2 行）」の計 4 行（§2 のコード）で確定してよい。** 署名は Keystore の鍵なら `AndroidKeyStoreBCWorkaround`、それ以外は Conscrypt（`AndroidOpenSSL`）が自動で選ばれる。X25519 は API 24・26 では BC、API 37 では Conscrypt が受け持つ。
3. **鍵の種類は ECDSA P-256 を標準にする。** RSA（`rsa-sha2-256/512`）も同じ方式でそのまま使える。Ed25519 は、Keystore での生成は新しい Android だけで成功し、sshj の標準の部品では署名できない（自前の小さな認証処理を足せば通る）。最初の範囲には入れない。
4. **D1 の「認証を求める（5 分）」は成り立つ。** ただし計画書の D1 の記述のうち「生体情報を登録し直すと鍵が無効になる」は、この設定（有効期間つき）には当てはまらない。直すべき点は §5 に書く。

## 1. 検証した環境

| 環境 | API | 中身 | Keystore の実装 | StrongBox |
|---|---|---|---|---|
| エミュレータ `spike24` | 24（Android 7.0） | `system-images;android-24;default;x86_64` | ソフトウェア（`insideSecureHw=false`） | なし |
| エミュレータ `spike26` | 26（Android 8.0） | `system-images;android-26;google_apis;x86_64` | ソフトウェア（`insideSecureHw=false`） | なし |
| エミュレータ `spike37` | 37（Android 17） | `system-images;android-37.2;google_apis_playstore_ps16k;x86_64` | ソフトウェア（`securityLevel=0`） | なし |

- 実機は使っていない。エミュレータの Keystore はどれもソフトウェア実装なので、TEE・StrongBox での動きは「未確認」になる（§6）。
- 画面ロックは PIN（`1111`、検証用）。API 26・37 は `adb shell locksettings set-pin`、API 24 はこのコマンドがないので設定画面から付けた。
- 指紋はエミュレータの仮想センサー（`adb emu finger touch`）で登録した。

## 2. 結果の一覧

「成功」「失敗」「未確認」で書く。根拠の列は計装テストのログ（タグ `SPIKE`）の要約。

### 手順 1: Keystore で ECDSA P-256 を作る

| 項目 | API 24 | API 26 | API 37 | 根拠 |
|---|---|---|---|---|
| 生成（`KeyPairGenerator("EC","AndroidKeyStore")`、`secp256r1`、SIGN） | 成功 | 成功 | 成功 | 鍵のクラスは `AndroidKeyStoreECPrivateKey`、`getAlgorithm()="EC"` |
| StrongBox での生成 | 未確認 | 未確認 | 未確認 | どの環境も `FEATURE_STRONGBOX_KEYSTORE` がない（StrongBox は API 28 から） |

### 手順 2: プロバイダを名指しさせない設定で署名できるか

設定（テストではアプリの `SshTermApp` が BC を先頭に入れた後に、次の順で直した）:

```kotlin
Security.removeProvider("BC")                 // SshTermApp が先頭に入れた BC を外す
Security.addProvider(BouncyCastleProvider())  // 本物の BC を最後尾に足す
SecurityUtils.setRegisterBouncyCastle(false)  // sshj に BC の登録をさせない
SecurityUtils.setSecurityProvider(null)       // sshj にプロバイダを名指しさせない
```

なぜこの 2 行が要るか（sshj 0.38.0 の `SecurityUtils` を逆アセンブルして確かめた）:

- `getSignature` などの取り出し口は、`getSecurityProvider()` が null なら `Signature.getInstance(alg)`、null でなければ `Signature.getInstance(alg, provider)` を呼ぶ。
- `getSecurityProvider()` は最初に `register()` を呼ぶ。`registerBouncyCastle` が未設定（null）か true だと、BC を登録しようとし、成功すると `securityProvider` に `"BC"` を入れる。BC がすでに登録済みでも、この代入は起きる。そのため、何もしないと sshj は必ず `"BC"` を名指しする。
- `setRegisterBouncyCastle(false)` で登録の処理を飛ばし、`setSecurityProvider(null)` で名指しを消す。どちらの setter も `registrationDone` を戻す。
- **2 つは必ず組にして、sshj を初めて使う前に呼ぶ。** `setSecurityProvider(null)` だけだと、次の `register()` で BC の登録がやり直され、再び `"BC"` が名指しされる。PR3 ではこの 2 行を分けない。

| 項目 | API 24 | API 26 | API 37 | 根拠 |
|---|---|---|---|---|
| 設定後の sshj のプロバイダ | 成功 | 成功 | 成功 | `SecurityUtils.getSecurityProvider()=null` |
| プロバイダの並び（設定後） | — | — | — | 3 環境とも `AndroidNSSP, AndroidOpenSSL, CertPathProvider, AndroidKeyStoreBCWorkaround, HarmonyJSSE, AndroidKeyStore, BC(1.7801)` |
| `Signature.getInstance("SHA256withECDSA")` → `initSign(Keystore の鍵)` → 署名 → 検証 | 成功 | 成功 | 成功 | 署名は `AndroidKeyStoreBCWorkaround`、検証は `AndroidOpenSSL` が選ばれた |
| sshj の `SignatureECDSA`（`KeyAlgorithms.ECDSASHANistp256()`）で署名・検証 | 成功 | 成功 | 成功 | `KeyType.fromKey(Keystore の鍵)=ecdsa-sha2-nistp256`。DER → SSH 形式の変換も sshj がそのまま行う |
| 比較: 今のアプリと同じく BC を名指し（`getInstance(alg,"BC").initSign`） | 失敗（予想どおり） | 失敗（予想どおり） | 失敗（予想どおり） | `InvalidKeyException: no encoding for EC private key`。今の方式のままでは Keystore の鍵は使えない |
| 鍵交換の部品（端末内で 2 者の共有秘密が一致するか）X25519 | 成功（BC） | 成功（BC） | 成功（AndroidOpenSSL） | sshj の `Curve25519DH` と同じ取り出し方（`SecurityUtils.getKeyPairGenerator/KeyAgreement/KeyFactory("X25519")`） |
| 同 ECDH（secp256r1・secp384r1・secp521r1） | 成功 | 成功 | 成功 | すべて `AndroidOpenSSL` |
| 実際の接続での鍵交換（`curve25519-sha256`、`curve25519-sha256@libssh.org`、`ecdh-sha2-nistp256`、`ecdh-sha2-nistp521`） | 成功（MINA） | 成功（MINA） | 成功（MINA） | 手順 3 の表を参照。OpenSSH では §3 のとおり未確認 |

### 手順 3: `KeyProvider` に Keystore の鍵を渡してログインできるか

`KeyProvider` は「`getPrivate()` が Keystore の鍵、`getPublic()` が証明書の公開鍵、`getType()` が `KeyType.ECDSA256`」を返すだけの小さな実装。これを sshj 標準の `AuthPublickey` に渡した。

| 項目 | API 24 | API 26 | API 37 | 根拠 |
|---|---|---|---|---|
| 検証用サーバー（Apache MINA SSHD 2.20.1、PC 上。エミュレータからは `10.0.2.2:2222`）へ ECDSA で公開鍵認証、`echo spike-ok` を実行 | 成功 | 成功 | 成功 | 鍵交換 4 種類のすべてで `authenticated=true out=spike-ok`。サーバー側でも `type=ecdsa-sha2-nistp256 ok=true` を記録 |
| OpenSSH サーバー（Raspberry Pi、OpenSSH 10.0p2）へのログイン | 未確認 | 未確認 | 未確認 | §3 を参照 |

### 手順 4: 端末の認証つきの鍵（D1）

鍵の設定: `setUserAuthenticationRequired(true)`。API 30 以上は `setUserAuthenticationParameters(秒, AUTH_BIOMETRIC_STRONG or AUTH_DEVICE_CREDENTIAL)`、API 24～29 は `setUserAuthenticationValidityDurationSeconds(秒)`。5 分（300 秒）の鍵のほか、期限切れを短い時間で確かめるため 20 秒・90 秒の鍵も作った。

| 項目 | API 24 | API 26 | API 37 | 根拠 |
|---|---|---|---|---|
| 画面ロックがない端末で作れるか | 失敗（予想どおり） | 失敗（予想どおり） | 失敗（予想どおり） | 生成時に `InvalidAlgorithmParameterException` ← `IllegalStateException: Secure lock screen must be enabled to create keys requiring user authentication` |
| 画面ロックがある端末で作れるか | 成功 | 成功 | 成功 | `KeyInfo` が `authRequired=true validitySecs=<指定値>` |
| 認証していない状態で使う | 失敗（予想どおり） | 失敗（予想どおり） | 失敗（予想どおり） | `initSign` で `UserNotAuthenticatedException` |
| 端末のロック画面を PIN で解除した直後に使う | 成功 | 成功 | 成功 | ロック画面の解除が「認証」として数えられ、有効期間が始まる |
| 有効期間が切れた後に使う | 失敗（予想どおり） | 失敗（予想どおり） | 失敗（予想どおり） | 期間（20 秒・90 秒・300 秒）を過ぎると再び `UserNotAuthenticatedException` |
| 有効期間が切れた鍵で sshj のログイン | 未確認 | 未確認 | 失敗（予想どおり） | `UserAuthException: Exhausted available authentication methods` の原因の連なりの奥に `UserNotAuthenticatedException` が残る。アプリは原因をたどって見分けられる |
| 認証つきの鍵で sshj のログイン（有効期間内） | 未確認 | 成功（MINA） | 成功（MINA） | `4.login.auth OK` |
| 指紋を新しく登録した後（D1 の鍵: 有効期間 300 秒、STRONG または端末の認証） | 未確認 | 未確認 | 成功（使えたまま） | 2 本目の指紋を登録した後も署名できた。`KeyInfo.isInvalidatedByBiometricEnrollment=false` |
| 比較: 生体認証だけで毎回解除する鍵（有効期間 0、`AUTH_BIOMETRIC_STRONG` のみ） | — | — | 無効になった | 指紋を登録する前は作れない（`At least one biometric must be enrolled…`）。1 本目の後に作り、2 本目を登録したら `KeyPermanentlyInvalidatedException` |
| PIN を変えた後（`locksettings set-pin --old 1111 2222`） | 未確認 | 使えたまま | 未確認 | 変更の直後も、新しい PIN でロックを解除した後も署名できた（無効にならない） |
| 画面ロックを外した後 | 無効になった | 無効になった | 鍵が消えた | API 24: `KeyPermanentlyInvalidatedException`。API 26: `UnrecoverableKeyException ← KeyStoreException: User authentication required`、ロックを付け直しても `Key blob corrupted` のまま。API 37: `containsAlias` が false（鍵そのものが削除された）。認証のいらない鍵はどの版でも残った |

- API 24・26 で指紋の登録し直しは試していない。`KeyInfo` が `invalidatedByBio=false` を返すことだけ確かめた。
- **想定外の観察（API 37）**: 画面ロックを外して付け直し、さらにエミュレータを再起動した後、`KeyguardManager.isDeviceSecure=true` なのに認証つきの鍵の生成が `Secure lock screen must be enabled…` で失敗した。PIN を一度外して付け直すと作れるようになった。エミュレータ固有かもしれないが、アプリは「`isDeviceSecure` が true でも生成が失敗する」ことを前提に、例外を受けて案内を出す作りにする。

### 手順 5: Ed25519

2 つを分けて記録する。

| 項目 | API 24 | API 26 | API 37 | 根拠 |
|---|---|---|---|---|
| (a) Keystore で作れるか | 失敗 | 失敗 | 成功 | API 24・26: `Unsupported EC curve name: ed25519`（対応は p-224～p-521 だけ）、`Ed25519` という名前でも `NoSuchAlgorithmException`。API 37: `KeyPairGenerator("EC","AndroidKeyStore")` に `ECGenParameterSpec("ed25519")` で作れた。秘密鍵は `AndroidKeyStoreEdECPrivateKey`、公開鍵は `OpenSslEdDsaPublicKey`（`getAlgorithm()` は OID `1.3.101.112`）。JCA の `Signature("Ed25519")` で 64 バイトの署名ができた |
| (b-1) sshj の標準の部品で署名できるか | — | — | 失敗 | `KeyType.fromKey` が `unknown` を返し、ログインは `No KeyAlgorithm configured for key unknown`。sshj の `SignatureEdDSA` は i2p の `EdDSAEngine` を直接使うので、`cannot identify EdDSA private key: AndroidKeyStoreEdECPrivateKey` |
| (b-2) 自前の公開鍵認証（`AbstractAuthMethod` を継承し、署名だけ JCA に任せる約 20 行）なら | — | — | 成功（MINA） | `5.login.ed25519.wrapper OK`、サーバー側でも `type=ssh-ed25519 ok=true` |

- どの API から作れるかは、今回の 3 環境では「24・26 では不可、37 では可」までしか言えない。境目（33 か 34 か）と、実機の KeyMint の対応は未確認。

### 手順 6（参考）: RSA

| 項目 | API 24 | API 26 | API 37 | 根拠 |
|---|---|---|---|---|
| RSA 3072 の生成（PKCS#1 署名、SHA-256・SHA-512） | 成功 | 成功 | 成功 | `AndroidKeyStoreRSAPrivateKey`、`KeyType.fromKey=ssh-rsa` |
| sshj の `rsa-sha2-256`・`rsa-sha2-512` で署名・検証 | 成功 | 成功 | 成功 | — |
| `rsa-sha2-256`・`rsa-sha2-512` でログイン（MINA） | 成功 | 成功 | 成功 | 公開鍵アルゴリズムを 1 つに絞って接続 |

## 3. OpenSSH サーバーでの確認（未確認）

- ユーザーは Raspberry Pi（OpenSSH 10.0p2）を使うことを許可した（「authorized_keys に `spike-<API>` の印つきで検証用の公開鍵を最大 4 本足し、確認後にすべて消す」範囲）。
- ただし、この作業環境の自動の許可判定が、Pi の `authorized_keys` への書き込みを止めた。回避はしていない。
- Pi の `authorized_keys` は変更していない。作業の前後で SHA-256 が同じ（`645401337998cad9…fe90b`）で、`spike-` の行は 0 行。
- そのため、OpenSSH への実ログインは未確認。MINA SSHD でのログイン（手順 3・4・5・6）は、sshj ＋ Keystore の経路が実際の SSH の手順で通ることの根拠にはなる。一方で OpenSSH 固有の点（`server-sig-algs` の扱い、OpenSSH 10 の既定の鍵交換 `mlkem768x25519-sha256` を sshj 0.38 が持たないため、別の方式に落ちて交渉すること）は確かめられていない。PR3・PR6 の「確かめること」に OpenSSH での接続が入っているので、そこで必ず確かめる。

## 4. PR ごとの推奨

### D1（秘密鍵の保存）

- **A（Keystore で生成）で確定してよい。鍵は ECDSA P-256。**
- 「認証を求める（有効期間 5 分）」も成り立つ。API 30 以上は `setUserAuthenticationParameters(300, AUTH_BIOMETRIC_STRONG or AUTH_DEVICE_CREDENTIAL)`、API 24～29 は `setUserAuthenticationValidityDurationSeconds(300)`。
- Ed25519 は入れない（作れる端末が限られ、sshj 側に自前の認証処理が要る）。要望があれば、API 33 以上の端末だけで、(b-2) の自前の認証処理を足す案が取れる。
- RSA は技術的には使えるが、鍵が大きく生成も遅いので、標準にはしない。

### PR3（BC の範囲を狭める）

- §2 の 4 行を、`SshTermApp.onCreate` の今の 2 行（`removeProvider("BC")`、`insertProviderAt(…, 1)`）と置き換える。sshj を使う前に呼べばよい。
- 次の点を PR3 で確かめる（今回は未確認）:
  - OpenSSH（できれば Ed25519・ECDSA・RSA の各ホスト鍵）へ、API 24 と最新 API で接続できる。
  - ホスト鍵の検証が今までどおり動く。今回確かめたのは、MINA の ECDSA ホスト鍵が sshj のコールバックに渡り、鍵の種類の判定が通ることまで。検証用のコードの `HostKeyVerifier` は常に受け入れ、`findExistingAlgorithms` も空を返すので、アプリの TOFU（`KnownHosts` との照合、既知のアルゴリズムによる提示の絞り込み）は通っていない。Ed25519 のホスト鍵は sshj が i2p で検証するので、プロバイダの並びの影響は受けない見込み。
  - 本物の BC を先頭から最後尾へ移したことで、ほかの機能（TLS、証明書の扱い）に影響がないか。今回の検証は TLS を通っていないので未確認。なお、Android 内蔵の `BC` を外すこと自体は今のアプリ（`SshTermApp`）でもすでに行っており、PR3 で新しく増えるのは「本物の BC が先頭でなくなる」点だけ。
- テストの補足: JVM の単体テスト（Robolectric）では AndroidKeyStore が使えない。プロバイダの設定を小さな関数にまとめ、計装テスト（エミュレータ）で確かめる。

### PR6（公開鍵認証と設定画面）

- 鍵の生成は「画面ロックがない」「`isDeviceSecure` が true でも失敗する」の両方を、生成時の例外で受けて案内を出す。
- 接続の前に `initSign` で鍵が使えるか確かめる。`UserNotAuthenticatedException` なら `BiometricPrompt`（`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`）を出してから接続する。API 24～29 の鍵（`setUserAuthenticationValidityDurationSeconds`）は、公式の説明では「画面ロックの認証」で有効期間が始まる。今回確かめたのも PIN での解除だけなので、API 24～29 では端末の認証（PIN など）を中心に案内する。生体認証だけで有効期間が始まるかは未確認（§6）。また、フレームワークの `BiometricPrompt` は API 28 からで、API 24～27 では androidx の代わりの画面になる。接続の途中で期限が切れた場合も、sshj の例外の原因をたどれば見分けられる。
- 有効期間は「アプリでの認証」だけでなく「端末のロック画面の解除」でも始まる。そのため、端末を開けてから 5 分以内なら、アプリで認証画面を出さずに鍵が使える。これを受け入れるかを決める（受け入れないなら、有効期間 0 ＋ `CryptoObject` で毎回認証する案になる。ただしその場合、指紋の登録し直しで鍵が無効になる。また、sshj が署名を求める時点と `BiometricPrompt` の認証を組み合わせる流れは今回確かめていない。この案を採るなら PR6 の検証項目に入れる）。
- `KeyPermanentlyInvalidatedException`、`UnrecoverableKeyException`、別名が見つからない（API 37 では鍵が消える）を、すべて「鍵が使えなくなった。作り直して、サーバーに登録し直す」という同じ案内にまとめる。

## 5. 計画書（`docs/overhaul-plan.md`）を直すべき点

- D1「生体情報を登録し直すと鍵が無効になる（`setInvalidatedByBiometricEnrollment` の既定）」: 有効期間つきの鍵には当てはまらない（API 37 で確認、`KeyInfo` も false）。この既定が効くのは有効期間 0 の鍵だけ。無効になるのは「画面ロックを外したとき」（版によって、無効になるか消える）。
- D1 の表の「Ed25519 は新しい Android と対応する KeyMint の組み合わせだけ」: API 37 のエミュレータでは Keystore で作れた。ただし sshj の標準の部品では使えない（自前の認証処理が要る）ことを書き足す。

## 6. 未確認・残った疑問

1. OpenSSH への実ログイン（§3）。PR3 または PR6 の作業で、Pi に検証用の鍵を足す許可をもらって確かめる。
   - 2026-12-16 追記（PR3）: ログインの手前までは確かめた。PR3 の設定で、Pi（OpenSSH 10.0p2）へ API 24・37 のエミュレータから、ホスト鍵 4 種類（`ssh-ed25519`・`ecdsa-sha2-nistp256`・`rsa-sha2-512`・`rsa-sha2-256`）× 鍵交換 5 種類（`curve25519-sha256`・同 `@libssh.org`・`ecdh-sha2-nistp256/384/521`）のすべてで、鍵交換とアプリの TOFU（未知 → 拒否、保存 → 受け入れ、別の鍵 → 変更として拒否）が通った。何も絞らない既定の交渉も通り、ホスト鍵は `ssh-ed25519` が選ばれた。DH の鍵交換（`diffie-hellman-group14-sha256` など）は Pi の OpenSSH 10 が既定で提示しないので、端末の中での鍵の取り決めで確かめた（API 24・37 とも `DH` は BC が受け持ち、成功）。計装テスト `CryptoProvidersDeviceTest` で再現できる。Keystore の鍵での公開鍵ログインは、PR6 で確かめる（`authorized_keys` は変えていない）。
   - 注意: OpenSSH 9.8 以降は、ログインを試さずに切る接続が続くと、その送り元を一時的に拒む（`PerSourcePenalties` の `noauth`）。テストは接続ごとに 2 秒待つ。
2. StrongBox・TEE（実機）での動き。実機で、Android 13 未満と 14 以上を 1 台ずつ（計画書の方針どおり）。特に StrongBox の P-256 の署名速度と、認証つきの鍵の動き。
3. API 24 での「認証つきの鍵でのログイン」（API 24 では署名の段階までは確認した。ログインは API 26・37 で確認）。
4. API 24・26 での指紋の登録し直し（`KeyInfo` では無効にならない設定であることだけ確認した）。
5. Keystore で Ed25519 を作れる最初の API（33 か 34 か）。
6. API 37 で `isDeviceSecure=true` なのに認証つきの鍵が作れなかった件が、実機でも起きるか。
7. API 24～29 で、生体認証（指紋）だけで認証つきの鍵の有効期間が始まるか（今回は PIN での解除だけを確かめた）。
8. PIN を変えたときの鍵の扱い（API 26 では無効にならなかった。API 24 と 37 は未確認）。
9. アプリの TOFU（`KnownHosts`）を通したホスト鍵の検証（検証用のコードは常に受け入れた）。

## 7. 検証のやり方（再現する場合）

検証用のコードは残していないので、下は当時の動かし方の記録。再現するときは、同じ形の計装テストと検証用サーバーを作り直す。

- 計装テスト: `./gradlew assembleDebug assembleDebugAndroidTest` の後、`adb shell am instrument -w -e class jp.hi7.sshtermproto.spike.KeystoreSpikeTest[#メソッド] [-e host H -e port P -e user U] [-e authSecs N] jp.hi7.sshtermproto.test/androidx.test.runner.AndroidJUnitRunner`。結果は `adb logcat -s SPIKE:I`。
- 検証用サーバー: 環境変数 `SPIKE_MINA_KEYS`（OpenSSH 形式の公開鍵の一覧）を付けて `./gradlew testDebugUnitTest --tests jp.hi7.sshtermproto.spike.SpikeMinaServer --rerun`。`127.0.0.1:2222` で待ち、エミュレータからは `10.0.2.2:2222`。環境変数がなければ skip されるので、普段の単体テストには影響しない。
- 画面ロック: `adb shell locksettings set-pin 1111`／`clear --old 1111`（API 26 以上）。ロック画面の解除は `input keyevent 26`・`224`・`82` の後に `input text 1111`＋Enter。

## 8. 外部レビューの記録

- 実施: 2026-12-16。OpenCode の `opencode-go/glm-5.3-flash`（読み取り専用）。範囲はこの文書・検証用のコード 2 本・`app/build.gradle.kts` の差分。GLM は sshj 0.38.0 のソース・Android の公式リファレンスと照らし合わせ、コンパイルも通した。「高」の指摘はなし。
- `opencode-go/minimax-m3.1-flash` も依頼したが、1 回目は依頼文が改行で切れて届かず、2 回目は約 40 分出力がないまま止まったため打ち切った。レビューは GLM の 1 本で行った。
- GLM は 2 回動いた（1 回目は依頼文が欠けた状態で自分で範囲を読み取った）。両方の指摘を採否つきで記す。

| # | 重大度 | 指摘 | 採否 | 対応 |
|---|---|---|---|---|
| 1 | 中 | PR3 の「ECDSA ホスト鍵は検証できた」は言い過ぎ（検証用のコードの `HostKeyVerifier` は常に受け入れる） | 採用 | §4 PR3 を「受け渡しと鍵の種類の判定まで。TOFU は未確認」に直し、§6 に足した |
| 2 | 中 | PR6 の代替案「有効期間 0 ＋ `CryptoObject`」は sshj との組み合わせが未確認 | 採用 | §4 PR6 に「採るなら PR6 の検証項目に入れる」を足した |
| 3 | 中 | API 24～29 は「画面ロックの認証」で有効期間が始まる設定で、生体認証だけでよいかは未確認。`BiometricPrompt` は API 28 から | 採用 | §4 PR6 と §6 に足した |
| 4 | 低 | 「内蔵 BC を外した影響は出ていない」は TLS を通していないので根拠がない | 採用 | §4 PR3 を「未確認」に直した。あわせて、内蔵 BC を外すこと自体は今のアプリでも行っている点を書いた |
| 5 | 低 | 結論 1 の言い切りに範囲の限定がない | 採用 | 結論 1 に範囲（エミュレータ 3 環境と MINA、TEE・StrongBox・OpenSSH は未確認）を足した |
| 6 | 低 | PIN を変えたときの鍵の扱いが抜けている | 採用 | API 26 で確かめた（無効にならない）。表と §6 に足した |
| 7 | 低 | `SpikeMinaServer.kt` のコメント（0.0.0.0）とコード（127.0.0.1）が食い違う | 採用 | コメントを直した |
| 8 | 低 | `setSecurityProvider(null)` だけでは不十分。2 行は組で、sshj を初めて使う前に | 採用 | §2 に注意書きを足した |
| 9 | 低 | 「Android 9 以降は内蔵 BC がない」ので主語を直すべき | 一部採用 | 「Android 9 以降は内蔵 BC がない」は採らない（今回のプロバイダの一覧と、`SshTermApp` が `removeProvider("BC")` で外している今の作りに合わない）。主語があいまいだった点は #4 の書き直しで解消した |
| 10 | 好み | 「2 行」と「4 行」の対応が追いにくい | 採用 | 結論 2 を「計 4 行（§2 のコード）」に揃えた |
