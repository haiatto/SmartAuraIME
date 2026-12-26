# Smart Aura IME

XREAL Aura (Android XR) 用のシステム IME。IME 自身が小さな Web サーバを持ち、スマホのブラウザから **文字入力・タッチパッド（マウス）・ショートカット** を Aura に送れる。スマホ側はアプリ不要で、ページを開いて4桁の番号を入れるだけ。

## 画面

![スマホ側の画面: 入力とタッチパッド / 設定 / カスタムボタンの配置](docs/images/screens.png)

| 入力とタッチパッド | 設定 | カスタムボタンの配置 |
|---|---|---|
| 上が Aura の入力欄の写し（そのまま編集できる）、中央がタッチパッド、下がボタン。⇧ で2枚目に切り替わる | よく使う項目だけ出し、残りは見出しを押すと開く | 部品を空き枠へドラッグ。Ctrl+D などは画面上のキーボードで作る。アプリごとに上書きできる |

## 入れ方

1. Aura のブラウザで [Releases](https://github.com/haiatto/SmartAuraIME/releases/latest) を開き、`SmartAuraIME-*.apk` を開いてインストールする（初回は「提供元不明のアプリ」の許可が要る）。
2. 新しい版が出たら、同じように APK を開いてインストールするだけで上書き更新される。設定・ペアリング・https の証明書はそのまま残る。

## 使い方

1. Aura にこのアプリを入れて、キーボードに「Smart Aura IME」を選ぶ。タッチパッドを使うなら Shizuku も動かしておく。
2. Aura でアプリを開くと、スマホで開く住所と4桁の番号が出る。
3. スマホのブラウザでその住所を開き、番号を入れる。次からは開くだけでつながる。

## できること

- **文字入力**: Aura で選んでいる入力欄が、スマホにそのまま映る。スマホで打つ・直す・変換すると、Aura にも入る。
- **タッチパッド**: 1本指で移動、タップでクリック、2本指でスクロールと右クリック。Shizuku が要る。
- **ボタン**: 戻る・アプリ・中心・音声入力など。空き枠には、好きなキーや Ctrl+D のような組み合わせ、定型文を置ける。アプリごとに変えることもできる。
- **つなぎ方を選べる**: ⚙ の「接続の切り替え」から、家の Wi-Fi・Tailscale・https・Bluetooth を選ぶ。Tailscale が遅いときは、近くの道に切り替える案内が出る（押したときだけ切り替わる）。

## つなぎ方

| つなぎ方 | 向いているとき | メモ |
|---|---|---|
| 同じ Wi-Fi / テザリング | ふだん | いちばん速い |
| Tailscale | 別のネットワークにいるとき | 暗号化される。テザリング中は遠回りで遅くなりやすい |
| https | 暗号化したいとき、Bluefy で使うとき | Aura が自分で証明書を作る。iPhone に1回だけ登録（⚙ →「https の準備」） |
| Bluetooth（おまけ） | Wi-Fi が使えないとき | Bluefy など対応ブラウザと https が要る |

## 必要なもの

- XREAL Aura（Android XR）
- タッチパッドと一部のボタンを使うなら [Shizuku](https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api)（Aura を再起動したら起動し直す）
- スマホはブラウザだけ（iPhone の Safari で確認）

## 全体の仕組み

```mermaid
flowchart TB
  subgraph Phone["📱 スマホ（Safari / Bluefy）"]
    Page["入力ページ<br/>index.html"]
  end

  subgraph Aura["🥽 XREAL Aura（Android XR）"]
    subgraph App["Smart Aura IME アプリ"]
      Hub["ServerHub<br/>接続の集約・ボタン保存"]
      Web["RemoteServer<br/>http :47650 / https :47670<br/>WebSocket"]
      Ble["BleServer<br/>Bluetooth LE (GATT)"]
      Tls["Tls<br/>証明書を Aura 内で発行<br/>鍵は Android Keystore"]
      Ime["AuraInputService<br/>（IME 本体）"]
      Bridge["MouseBridge"]
    end
    subgraph Shell["Shizuku（shell 権限の別プロセス）"]
      Mus["MouseUserService"]
      Uhid["/dev/uhid<br/>仮想マウス・仮想キーボード"]
    end
    Target["フォーカス中のアプリ<br/>（Chrome・Claude など）"]
    System["Android XR<br/>カーソル・戻る・アプリ一覧"]
  end

  Page -- "Wi-Fi / Tailscale<br/>WebSocket (JSON)" --> Web
  Page -. "Bluetooth（おまけ）" .-> Ble
  Web --> Hub
  Ble --> Hub
  Tls -. 証明書 .- Web
  Hub -- "文字・キー" --> Ime
  Ime -- "InputConnection" --> Target
  Ime -- "入力欄の内容を送り返す" --> Hub
  Hub -- "タッチパッド・組み合わせキー" --> Bridge
  Bridge -- AIDL --> Mus
  Mus --> Uhid --> System
```

- **文字入力**: スマホで打った文字は IME（`AuraInputService`）が受け取り、Aura で選んでいる入力欄にそのまま入れる。入力欄の中身はスマホに送り返して、スマホ側で編集できる。
- **タッチパッド**: Shizuku の権限で `/dev/uhid` に USB マウスに見える機器を作り、スマホの指の動きを流す。
- **Bluetooth**: Bluefy など Web Bluetooth に対応したブラウザなら、Wi-Fi なしでもつながる。https が必要なので、Aura が自分で証明書を発行する（iPhone に1回だけ登録）。
- **カスタムボタン**: 空き枠に好きなキー・組み合わせキー・定型文を置ける。中身は Aura に保存されるので、どのスマホから開いても同じ。

## ペアリングの流れ

```mermaid
sequenceDiagram
  participant P as スマホのページ
  participant A as Aura（IME）
  P->>A: ページを開く（http か https）
  A-->>P: 4桁の番号を入れてください
  Note over A: Aura の画面に番号を表示
  P->>A: 番号
  A-->>P: この端末専用の合言葉（ブラウザに保存）
  P->>A: WebSocket（合言葉つき）
  loop 使っている間
    P->>A: 文字・キー・指の動き
    A-->>P: 入力欄の内容・状態・遅れの確認
  end
```

## ファイル構成

| 部分 | 中身 |
|---|---|
| `AuraInputService.kt` | `InputMethodService`。届いた文字やキーを入力欄に入れ、入力欄の内容をスマホへ送る。Aura 側の小さな入力パネルもここ。 |
| `ServerHub.kt` | http・https・Bluetooth の接続をまとめる。カスタムボタンの保存先。 |
| `RemoteServer.kt` | NanoHTTPD + WebSocket。入力ページ、ペアリング、証明書の登録ページ（`/cert`）。 |
| `BleServer.kt` | Bluetooth LE の GATT サーバ。WebSocket と同じ JSON を流す。 |
| `Tls.kt` | Aura の中で認証局と証明書を作る。使えるアドレスを家の中・Tailscale・Aura の名前に限定。 |
| `Pairing.kt` | 4桁の番号と、端末ごとの合言葉。 |
| `MouseBridge.kt` / `MouseUserService.kt` | Shizuku 経由でタッチパッドとキーを Android に送る。 |
| `UhidMouse.kt` / `UhidKeyboard.kt` | `/dev/uhid` の仮想マウス・仮想キーボード。 |
| `MainActivity.kt` | アプリを開いたときの設定画面（IME の有効化、https、Bluetooth など）。 |
| `assets/index.html` | スマホ側のページ（1ファイル）。 |
| `tools/` | PC から Aura につないでアプリを入れるスクリプトなど。 |


## ビルド

JDK 17 と Android SDK（API 36）が要る。`build.ps1` でビルドし、`build.ps1 -Install` で Aura に入れる（中のパスは自分の環境に合わせる）。

公開用は `build.ps1 -Release`（出力: `build/SmartAuraIME-release.apk`）。署名の鍵はリポジトリに入れず、`~/.smartaura/release.properties`（`storeFile` `storePassword` `keyAlias` `keyPassword`）を読む。上書き更新できるのは同じ鍵で署名した APK だけなので、鍵はなくさないように保管する。バージョン番号は git のコミット数から自動で増える。PC から Aura につなぐのは `tools/Aura をつなぐ.cmd`。

細かい仕組みや試した記録は [docs/DETAILS.md](docs/DETAILS.md) に、編集するときの決まりは [AGENTS.md](AGENTS.md) にまとめてある。
