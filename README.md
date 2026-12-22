# Smart Aura IME

XREAL Aura (Android XR) 用のシステム IME。IME 自身が小さな Web サーバを持ち、スマホのブラウザから **文字入力・タッチパッド（マウス）・ショートカット** を Aura に送れる。スマホ側はアプリ不要で、ページを開いて4桁の番号を入れるだけ。

## 画面

![スマホ側の画面: 入力とタッチパッド / 設定 / カスタムボタンの配置](docs/images/screens.png)

| 入力とタッチパッド | 設定 | カスタムボタンの配置 |
|---|---|---|
| 上が Aura の入力欄の写し（そのまま編集できる）、中央がタッチパッド、下がボタン。⇧ で2枚目に切り替わる | よく使う項目だけ出し、残りは見出しを押すと開く | 部品を空き枠へドラッグ。Ctrl+D などは画面上のキーボードで作る。アプリごとに上書きできる |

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

## つながり方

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

## ペアリング

- スマホで開くのは `http://<AuraのLAN IP>:47650` だけ（パラメータなし）。
- 初めてのスマホは、Aura に出ている4桁の番号を入れる。成功するとその端末専用の合言葉をもらい、ブラウザ(localStorage)に保存。2回目以降はページを開くだけでつながる。
- 番号は一度使うか5回間違えると作り直す。登録済みスマホは設定画面で全解除できる。
- Aura の IP が変わるとブラウザ側では別サイト扱いになるので、もう一度番号入力が必要。

## Aura 側の表示

- IME のパネルは onEvaluateFullscreenMode=false にして、普通のキーボードと同じくアプリに付いて動く窓にしている（横長画面だと既定で全画面モードになり、固定されてしまうため）。
- アプリ「Smart Aura IME」を開くと、普通の動かせる窓で URL・番号・試し打ち欄が見られる。

## スマホの編集欄（Aura の入力欄をそのまま映す）

- Aura でフォーカスしている入力欄の中身（カーソル前後それぞれ最大2000字）を、スマホの編集欄にそのまま出す。カーソル位置・選択範囲も合わせる。
- スマホで打つ・消す・変換する（日本語変換はスマホの IME 任せ）と、前回との差分を `{"t":"replace","a","b","s"}` で送り、Aura は `setSelection(a,b)` + `commitText(s)` で置き換える。
- スマホでカーソル・選択範囲を動かすと `{"t":"sel","a","b"}` で Aura の選択も同じにする。
- 打った直後0.5秒と変換中は、Aura からの更新で欄を上書きしない（入力途中が崩れないように）。
- 1行の欄での改行は、文字としては入れずに Enter（検索・送信など）として送る。パスワード欄は●で表示し、スマホからは編集しない。

## タッチパッド（マウスカーソル操作）

- Android XR のマウスカーソルは本物の入力機器にしか反応しない（`input mouse` での送り込みや、ユーザー補助の重ね描きポインタは空間上で動かなかった）。
- そこで `/dev/uhid` に仮想USBマウスを作る（`UhidMouse`）。`/dev/uhid` は uhid グループしか開けないので、Shizuku の UserService（shell 権限の別プロセス `dev.smartaura.ime:mouse`、`MouseUserService`）で動かす。アプリ側は `MouseBridge` が AIDL (`IMouseService`) で動きを流す。
- 戻る／ホーム／タスクは同じ shell 権限で `input keyevent`。
- ユーザー補助 `PointerService` は窓も重ね描きも出さない常駐用。キーボードを出していない時もサーバと仮想マウスを動かし続ける。
- 必要なもの: Aura で Shizuku が動いていること（再起動後はワイヤレスデバッグから Shizuku を起動し直す）、このアプリへの Shizuku の許可。
- パスワード欄は既定で●（伏字）。ページ左上の目のマークで表示／伏せるを切り替え（欄が変わると伏字に戻る）。
- ダブルタップ・ドラッグ（ページ右上の ⚙ でオン/オフ、既定オフ、libinput と同じ形）: タップでは押す信号だけ送り、放すのは0.3秒待つ。その間にまた触れて動かせば押したままドラッグ、動かさず離せばダブルクリック。最初のタップが別のクリックにならない代わりに、オンの間はタップの放すが0.3秒遅れる。
- ドラッグロック（⚙、既定オフ）: ドラッグ中に指を離しても押したまま。次に触れて動かせば続き、動かさずにタップすると放す。
- ⇧（2段目左、元の Tab の位置）: タップで第2レイヤ（第2のボタンを1回押すと戻る）、長押し0.4秒で第2レイヤに固定（もう一度タップで解除）。第2レイヤは今は Tab と空き枠だけ（.l1 / .l2 クラスで出し分け）。
- 物理キーボード: この IME が選ばれている時に物理キーボードで文字キー（修飾なし/Shiftのみ）を打つと、Gboard（無ければ音声専用以外の別IME）に自動で切り替える（最初の1キーは捨てる）。スマホのキーボードボタンが紫の「戻す」になり、押すと Shizuku 経由でこの IME に戻る。
- 変換中の文字: スマホで変換中の間は変換中の文字全体を comp:true の replace で送り、Aura 側は setComposingText のまま残す（下線つきの変換中に見える）。変換が終わると同じ範囲を確定（comp:false）で送って finishComposingText。
- 物理キーボードとして送る（⚙ のカスタムボタンの下、既定オフ）: Shizuku 側で /dev/uhid に USB キーボードに見える機器を作る（UhidKeyboard）。オンの間は ？・🎤・中心とカスタムボタンの組み合わせキーをそこから送る（オフだと input コマンドで送るので、Claude の Ctrl+D など効かないアプリがある）。物理キーボード扱いになるので入力バーが隠れることがある。
- 1段目の「左・中・右」= マウスボタン。押している間だけ押したまま（別の指でパッドを動かすとドラッグ、右端の帯で押したままスクロール）。矢印・行頭・行末は外して空き枠にした。
- 🎤 = いまは Google の音声入力キーボードに一時的に切り替える方式（VOICE_VIA_IME=true）。スマホの 🎤 をもう一度押すと Shizuku 経由の `ime set` でこの IME に戻る。切り替え中はスマホからのカーソル操作・欄の表示は止まる（タッチパッドは動く）。false にすると、この IME の中で端末標準の音声認識（SpeechRecognizer）を使う。押すとオン（赤く点滅）、ひと区切りごとに確定しながら聞き続け、もう一度押すとオフ。入力欄から離れても自動でオフ。話し中の文字は変換中として入り、確定で確定。IME を切り替えないので、話している間もカーソル操作できる。マイク許可（RECORD_AUDIO）はアプリを開いたときに聞く。中心 = Meta+R（中心を再設定）、？ = Meta+/（ショートカット一覧）。どちらも Shizuku 経由の input keycombination。
- スマホのページは1画面: 上が入力欄（Aura の欄を映す）、真ん中がタッチパッド、下がキー（⌫ 行頭 ↑ 行末 Tab ⏎ / 戻る ← ↓ → アプリ タスク）と、一番下に大きな「⌨ キーボードを出す／しまう」ボタン。Aura の入力欄が選ばれても自動ではキーボードを出さない（使いにくかったので廃止）。パッドに触ってもスマホのキーボードは閉じない。
- パッド: 1本指で移動、タップでクリック、2本指タップで右クリック、2本指でスクロール、長押しでボタンを押したまま（そのまま動かすとドラッグ、離すと放す）。
- XR ではホームキーが全部の窓を片付けるので、ボタンは「アプリ」（KEYCODE_ALL_APPS）にしている。

## ビルド

JDK 17 と Android SDK (API 35) が必要。Android Studio で開くのが一番楽。

```
gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Aura 側の IME パネル

- 角丸・半透明の1行パネル（高さ 48dp、幅は中身に合わせて中央寄せ）: 状態の点（緑=スマホ接続中）、未接続時は Wi-Fi と Tailscale 短い名前（有効なとき）と番号、🎤（音声入力、聞き取り中は赤）、⌫（押し続けると連続）、⚙（アプリを開く）、⌨（押すと次のキーボード、長押しでキーボードの一覧）。
- 音声入力中・物理キーボード中はこのパネルが隠れるので、その間はスマホの ⌫ だけ Shizuku 経由（op: del）で効く。
- 接続先の全部（Wi-Fi / Tailscale 名 / IP）と登録済みスマホの管理はアプリの画面で見る。

## 通信と暗号化

- 通信は平文の http / ws。暗号化したい場合は、スマホと Aura の両方で Tailscale をオンにして Tailscale のアドレスで開く（Tailscale が暗号化する）。ページ右上に「🔒Tailscale」か「暗号化なし」を表示。
- 公衆 Wi-Fi は端末間の隔離でつながらないことが多い。外ではスマホのテザリングに Aura をつなぐか、Tailscale を使う。
- 接続の生存確認: スマホは3秒ごとに ping、サーバは pong を返す。8秒返事がなければスマホ側がつなぎ直す。画面に戻ったときも確認。
- adb に同じ Aura が2つ見えるときは `$env:ANDROID_SERIAL` で1つ選んでから `build.ps1 -Install`。

## 既知の課題 / 次にやること

- 実機（Aura + Android の Chrome/Gboard、iPhone Safari）での composition イベントの挙動確認
- 通信は平文 HTTP（LAN前提）。必要なら後で暗号化を検討
- IMEが選択されていない間はサーバも止まる

## 住所の切り替え（Tailscale ⇄ LAN）
- Tailscale の住所で開いたページは、接続後と1分おきに `/routes` で LAN の住所を聞き、両方に WebSocket で ping を打って往復時間を比べる。LAN がはっきり速い（0.7倍未満かつ15ms以上差）ときだけ、上に「近くの直接の道が使えます［切り替える］」を出す。
- ［切り替える］は `/handoff` で60秒・1回きりの番号をもらい、`http://LAN/#h=番号` へ移動。移った先は `/redeem` で合言葉に替えて保存するので、4桁番号の入れ直しはいらない。
- LAN の住所で開いていて6秒以上届かないときは、前に覚えた Tailscale の住所へのリンクを出す。
- iPhone のテザリング中は、Tailscale 経由だと iPhone のモバイル回線と中継サーバを回るため遅い（実測: LAN 平均25ms、Tailscale 平均166ms）。

## Bluetooth 接続（試験）

Wi-Fi の代わりに Bluetooth LE で、同じページ・同じ操作をする。既定はオフ。

- Aura: アプリ画面の「Bluetooth 接続（試験）」をオン（Bluetooth の許可が要る）。待ち受け中だけ電波を出す。
- スマホ: iPhone の Safari は Web Bluetooth に未対応なので、対応ブラウザ（Bluefy など）でいつものページを開き、⚙ の「Bluetooth でつなぐ」をオン。
- 暗号化された接続（OS のペアリング）でしか書き込めず、その上で Wi-Fi と同じ合言葉か4桁番号を確かめる。
- Bluefy は http のページを開けない（真っ白になる）ので、下の https で開く。PC 経由の中継（`tools/aura_relay.py`）は 2026-12-22 に停止済みで、もう使っていない。
- Bluefy はキーボードの分だけ表示範囲を縮めるので、ページ側で大きさを固定して Safari と同じ見え方にしている（`html.inapp`）。
- PC から Aura への再ペア設定とアプリの更新は `tools/Aura をつなぐ.cmd`。
- `BleServer.kt`: RX（書き込み）/ TX（通知）で WebSocket と同じ JSON を運ぶ。各かたまりの先頭1バイトが 1 なら1通の終わり。

## https（試験）
- アプリ画面の「https（試験）」をオンにすると、Aura の中で証明書を作り、https（47670〜）でも待ち受ける。http（47650〜）はそのまま。
- 発行元の鍵は AndroidKeyStore の中（取り出せない）。使える相手はプライベート IP・Tailscale の IP・この Aura の Tailscale 名だけに制限。2年で期限切れ → 作り直して登録し直し。
- サーバー用の証明書は今の住所あてに自動発行（鍵はメモリだけ）。Wi-Fi の住所が変わっても iPhone の登録し直しは不要。
- iPhone への登録手順は `http://<Aura>:47650/cert`。アプリを消すと鍵も消えるので、iPhone 側のプロファイルも削除する。
- 実装は `Tls.kt`。

## つながりの遅れの表示
- ページ右上の「○ms」は、3秒ごとの生存確認の往復時間（直近1分の中央値）。追加の通信はしない。
- ⚙ の「計測モード」をオンにすると 0.5秒ごとに測り、Bluetooth 使用中は比較用に Wi-Fi もつないで並べて表示する。

## Bluetooth の間隔（30ミリ秒 → 15ミリ秒）を試した記録（2026-12-22）
- 同じ接続に connectGatt して requestConnectionPriority(HIGH) → 11.25〜15ミリ秒の要求になり、iPhone が拒否（status 26、30ミリ秒のまま）。Apple の下限は 15ミリ秒。
- ちょうど 15ミリ秒を頼む requestLeConnectionUpdate は、一般のアプリからは Android が拒否（非公開 API）。
- 残る案: Shizuku（shell 権限）側から頼む。未実施。上の試験コードは外してある。

## カスタムボタン
- 空き枠（1枚目に3つ、⇧ の2枚目に13）に、キー・組み合わせキー・定型文・Aura の操作を割り当てられる。⚙ →「カスタムボタンを配置」（部品を枠へドラッグ、または部品をタップ → 枠をタップ）、または空の枠を長押し。
- 中身は Aura 側に保存（SharedPreferences "buttons"）。どのスマホ・どのアドレスから開いても同じ。
- 送り方: 入力欄がある時のコピーや矢印などは IME から（`t:"key"`）、それ以外は Shizuku の `input keycombination` / `keyevent`（`op:"combo"`）。
- アプリごとの上書き: 配置画面の上で「○○ だけ」を選んで置くと、そのアプリで入力しているときだけ、その枠がそのボタンになる（`slots['@apps'][パッケージ名]`）。上書きのない枠は共通のボタン。今のアプリは、最後に入力欄を選んだアプリ。
