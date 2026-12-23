# AGENTS.md

AI エージェント（と人）がこのリポジトリを編集するときの手引き。全体像と画面は [README.md](README.md) を先に見ること。

## これは何か

XREAL Aura（Android XR）用のシステム IME。IME の中で Web サーバ（http / https / WebSocket）と Bluetooth LE サーバが動き、スマホのブラウザから文字・タッチパッド・ショートカットを Aura に送る。スマホ側はアプリなし（`app/src/main/assets/index.html` の1ファイル）。

## 構成の要点

- `AuraInputService.kt`: IME 本体。`currentInputConnection` に文字やキーを入れ、入力欄の内容をスマホに返す。
- `ServerHub.kt`: http・https・BLE の接続をまとめて、メッセージを振り分ける。`t:"ptr"` は `MouseBridge`、それ以外は IME。カスタムボタンの保存（SharedPreferences `buttons`）もここ。
- `RemoteServer.kt`（NanoHTTPD + WebSocket）、`BleServer.kt`（GATT）、`Tls.kt`（Aura 内で CA と証明書を発行）、`Pairing.kt`（4桁番号と端末ごとの合言葉）。
- `MouseBridge.kt` → AIDL → `MouseUserService.kt`（Shizuku の shell 権限プロセス）→ `UhidMouse` / `UhidKeyboard`（`/dev/uhid`）。
- メッセージは JSON。スマホ → Aura: `commit` / `key` / `ptr` / `slots` など。Aura → スマホ: `field` / `caps` / `slots` / `voice` / `away` など。新しい種類を足すときは両側（`index.html` と Kotlin）をそろえる。

## ビルドと実機への導入

- 必要なもの: JDK 17、Android SDK（compileSdk / targetSdk 36）、Gradle 9.x。
- `build.ps1` は作者の PC のパス（Unity 付属の JDK、SDK の場所）を直書きしている。別の環境では、パスを直すか `gradle assembleDebug` を直接使う。`local.properties` はコミットしない。
- 実機: `adb install -r build/SmartAuraIME.apk` のあと `adb shell ime set dev.smartaura.ime/.AuraInputService`。入れ直すと IME が再起動して、スマホとの接続が数秒切れる。
- PC から Aura へのワイヤレスデバッグ接続は `tools/connect_aura.ps1`（`tools/Aura をつなぐ.cmd`）。

## 守ること

- **AIDL（`IMouseService.aidl`）を変えたら `versionCode` を上げる。** 上げないと Shizuku 側に古いサービスが残る。
- **入力した文字・合言葉・番号をログに出さない。** デバッグ用ログ（`DEBUG_SYNC` / `DEBUG_FOCUS`）も中身は出さない作りを保つ。
- **証明書の制限を緩めない。** `Tls.kt` の CA は使えるアドレスを家の中の範囲・Tailscale（100.64/10）・Aura の名前に限定している（name constraints）。鍵は Android Keystore から出さない。
- **入力ページを外部サーバに置く形にしない。** ページは Aura から配る（将来のスキン機能もその前提）。`pages/` は試験用の名残。
- **ホームキー（`home`）を送らない。** Android XR では全部の窓が閉じる。
- `isHardwareTyping` は仮想デバイス（adb / Shizuku の `input`）のキーを無視する。キーの送り方を変えるときは、物理キーボード扱いで別の IME に切り替わらないか確認する。
- 組み合わせキーは、設定「物理キーボードとして送る」がオンのときだけ仮想キーボード（uhid）から送る。一時的に作る方式は、ちらつくので採用しない。
- Bluefy などアプリ内ブラウザでは、キーボードが出ると画面が縮む。`html.inapp` で高さを固定して Safari と同じ見え方にしている。
- Bluetooth は「おまけ」扱い。接続間隔を 15ms にする試みは iPhone / Android の制限で不可（docs/DETAILS.md に記録あり）。

## 変更の確かめ方

- スマホ側のページは、PC のブラウザで偽の WebSocket を差し込んで動かすと速い（`index.html` の最初の `<script>` の前に、`WebSocket` を置き換えるスクリプトを入れて、`W.onmessage({data: JSON.stringify({...})})` で Aura からのメッセージを再現する）。スマホ幅（390×844）でも見る。
- 書き換えたあとは `node --check` で JavaScript の文法を確かめる。
- 実機では `adb logcat` の `ServerHub` / `BleServer` / `MouseBridge` / `Tls` で起動を確認する。

## 書き方

- コメント・UI の文言は日本語。利用者向けの文言は短く、専門用語を避ける。
- ファイルは UTF-8、改行は LF。
- README は使う人向けに短く保つ。仕組みの細かい話は `docs/DETAILS.md` に書く。README の画像は `docs/images/`。構成図は README の Mermaid を更新する。
