package dev.smartaura.ime

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.TextView
import org.json.JSONObject

/**
 * システムIME本体。
 * 選択されている間ずっと RemoteServer を動かし、スマホから届いたイベントを
 * いまフォーカスしている入力欄へ流し込む。
 *
 * 日本語変換はスマホ側のIMEに任せる：
 *   compose = 変換中の文字列 → setComposingText（下線つき仮表示）
 *   commit  = 確定文字列     → commitText
 */
class AuraInputService : InputMethodService(), RemoteServer.Listener {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var pairing: Pairing
    private var clientCount = 0

    private var dotView: View? = null
    private var panelView: View? = null
    private var micView: android.widget.ImageView? = null
    private var statusView: TextView? = null

    override fun onCreate() {
        super.onCreate()
        pairing = Pairing.get(this)
        ServerHub.acquire(this, "ime")
        ServerHub.ime = this
        clientCount = ServerHub.clientCount
        // 音声入力キーボードから戻ってきた（この IME が作り直された）
        if (ServerHub.voiceImeActive) { ServerHub.voiceImeActive = false; main.postDelayed({ broadcastVoice("idle") }, 300) }
        if (ServerHub.hwImeActive) { ServerHub.hwImeActive = false; main.postDelayed({ ServerHub.sendAway() }, 300) }
    }

    override fun onDestroy() {
        voice.destroy()
        if (ServerHub.ime === this) ServerHub.ime = null
        ServerHub.release("ime")
        super.onDestroy()
    }

    // ---- 画面（Aura側に出るパネル：接続用URLと番号） ----

    /**
     * IME の窓を中身（パネル）の幅に縮めて下中央に置く。窓が横いっぱいのままだと、
     * パネルの左右の透明な部分まで当たり判定になり、後ろのアプリを触れない
     */
    private fun fitWindowToPanel() {
        val w = window?.window ?: return
        w.setLayout(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        w.attributes = w.attributes.apply { gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL }
    }

    /** 触れる範囲をパネルの部分だけにする（窓が縮まない環境でも、透明な部分は後ろへ通す） */
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val panel = panelView ?: return
        val loc = IntArray(2); panel.getLocationInWindow(loc)
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(loc[0], loc[1], loc[0] + panel.width, loc[1] + panel.height)
    }

    /** ⌫: 押すと1文字消す。0.4秒押し続けると連続で消す */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupBackspace(b: View) {
        val repeat = object : Runnable {
            override fun run() { if (b.isPressed && b.isShown) { deleteOne(); main.postDelayed(this, 60) } }
        }
        b.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    b.isPressed = true
                    main.removeCallbacks(repeat)
                    deleteOne()
                    main.postDelayed(repeat, 400)
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    b.isPressed = false
                    main.removeCallbacks(repeat)
                }
            }
            true
        }
    }

    private fun deleteOne() {
        val ic = currentInputConnection ?: return
        if (compA >= 0) { ic.finishComposingText(); compA = -1 } // スマホで変換中なら確定してから消す
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        scheduleFieldPush()
    }

    override fun onCreateInputView(): View {
        val v = layoutInflater.inflate(R.layout.input_view, null)
        // 窓の地を透明にして、角丸の半透明パネルだけが見えるようにする
        window?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        fitWindowToPanel()
        statusView = v.findViewById(R.id.status)
        dotView = v.findViewById(R.id.dot)
        panelView = v.findViewById(R.id.panel)
        // 🎤 → この IME の中で音声入力（もう一度押すと確定）
        micView = v.findViewById<android.widget.ImageView>(R.id.mic).apply { setOnClickListener { startVoice() } }
        updateMic()
        setupBackspace(v.findViewById(R.id.backspace))
        // 設定 → アプリ（接続先の一覧・番号・登録済みスマホの管理）を開く
        v.findViewById<View>(R.id.settings).setOnClickListener {
            startActivity(android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        // キーボード切替: 押すと次のキーボードへ、長押しでキーボードの一覧（標準 IME と同じ）
        val sw = v.findViewById<View>(R.id.switchIme)
        sw.setOnClickListener {
            if (!switchToNextInputMethod(false)) getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
        sw.setOnLongClickListener {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker(); true
        }
        refreshPanel()
        return v
    }

    /**
     * 横長画面では既定で「全画面(抽出)モード」になり、窓がアプリの上に固定されてしまう。
     * 普通のキーボードと同じく、アプリに付いて一緒に動く窓にするため常に false。
     */
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true // ハードウェアキーボード扱いの端末(XRのパック等)でも必ずパネルを出す
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (attribute != null && attribute.inputType != android.text.InputType.TYPE_NULL) requestShowSelf(0)
        selStart = attribute?.initialSelStart ?: -1; selEnd = attribute?.initialSelEnd ?: -1
        compA = -1
        if (DEBUG_SYNC || DEBUG_FOCUS) Log.d(TAG, "startInput pkg=${attribute?.packageName} restarting=$restarting type=0x${Integer.toHexString(attribute?.inputType ?: 0)} sel=$selStart..$selEnd ic=${currentInputConnection != null}")
        if (!restarting) revealPassword = false
        scheduleFieldPush()
    }

    override fun onFinishInput() {
        super.onFinishInput()
        if (DEBUG_SYNC || DEBUG_FOCUS) Log.d(TAG, "finishInput")
        if (voiceStarted && voice.listening) voice.stop() // 入力欄から離れたらマイクも止める
        scheduleFieldPush()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        selStart = newSelStart; selEnd = newSelEnd
        scheduleFieldPush() // 文字が増えた・消えた・カーソルが動いたときに呼ばれる
    }

    // ---- いまの入力欄の中身をスマホに見せる ----

    /** パスワード欄の中身をスマホに見せるか。既定は伏せる（●）。入力欄が変わるたびに伏せる状態へ戻す */
    private var revealPassword = false
    private var selStart = -1
    private var selEnd = -1

    private val pushField = Runnable { pushFieldNow() }
    // 調査用: 欄の内容を送ってからスマホに映るまでの時間を測る
    private var fieldSeq = 0
    private val fieldSentAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()


    private fun scheduleFieldPush() {
        main.removeCallbacks(pushField)
        main.postDelayed(pushField, 60) // 連続した変更はまとめて1回
    }

    private fun pushFieldNow() {
        val srv = ServerHub
        if (srv.server == null || clientCount == 0) return
        val ic = currentInputConnection
        val ei = currentInputEditorInfo
        val o = JSONObject().put("t", "field")
        if (DEBUG_SHAPE) { val q = ++fieldSeq; fieldSentAt[q] = android.os.SystemClock.uptimeMillis(); fieldSentAt.remove(q - 50); o.put("seq", q) }
        if (ic == null || ei == null || ei.inputType == android.text.InputType.TYPE_NULL) {
            if (DEBUG_SYNC || DEBUG_FOCUS) Log.d(TAG, "field inactive ic=${ic != null} ei=${ei?.packageName} type=0x${Integer.toHexString(ei?.inputType ?: 0)}")
            srv.broadcast(o.put("active", false).toString()); return
        }
        // 文字とカーソル位置を「同じ瞬間」に取る（getSurroundingText）。別々に取ると、アプリが文字を
        // 整形している途中（X の投稿欄など）でずれて、スマホ側の位置計算が狂う
        var before: String; var sel: String; var after: String; var start: Int
        val st = if (android.os.Build.VERSION.SDK_INT >= 31) ic.getSurroundingText(FIELD_CHARS, FIELD_CHARS, 0) else null
        if (st != null && st.selectionStart >= 0) {
            val t = st.text.toString()
            val s0 = st.selectionStart.coerceIn(0, t.length); val s1 = st.selectionEnd.coerceIn(s0, t.length)
            before = t.substring(0, s0); sel = t.substring(s0, s1); after = t.substring(s1)
            start = if (st.offset >= 0) st.offset + s0 else selStart
        } else {
            before = ic.getTextBeforeCursor(FIELD_CHARS, 0)?.toString() ?: ""
            sel = ic.getSelectedText(0)?.toString() ?: ""
            after = ic.getTextAfterCursor(FIELD_CHARS, 0)?.toString() ?: ""
            start = selStart
        }
        if (DEBUG_SHAPE) Log.d(TAG, "field start=$start sel=$selStart..$selEnd b=${before.length} s=${sel.length} a=${after.length}")
        if (DEBUG_SYNC) Log.d(TAG, "field pkg=${ei.packageName} start=$start selStart=$selStart st=${st?.offset} b=${before.length} s=${sel.length} a=${after.length}")
        o.put("active", true).put("password", isPassword(ei)).put("revealed", revealPassword)
        if (isPassword(ei) && !revealPassword) {
            o.put("before", "●".repeat(before.length)).put("sel", "●".repeat(sel.length)).put("after", "●".repeat(after.length))
        } else {
            o.put("before", before).put("sel", sel).put("after", after)
        }
        o.put("selStart", start)
        o.put("multi", (ei.inputType and EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) != 0)
        o.put("hint", ei.hintText?.toString() ?: "").put("app", ei.packageName ?: "").put("appName", appLabel(ei.packageName))
        srv.broadcast(o.toString())
    }

    private fun isPassword(ei: EditorInfo): Boolean {
        val cls = ei.inputType and android.text.InputType.TYPE_MASK_CLASS
        val v = ei.inputType and android.text.InputType.TYPE_MASK_VARIATION
        return (cls == android.text.InputType.TYPE_CLASS_TEXT && v in setOf(
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (cls == android.text.InputType.TYPE_CLASS_NUMBER && v == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        fitWindowToPanel()
        if (ServerHub.voiceImeActive) { ServerHub.voiceImeActive = false; broadcastVoice("idle") } // 音声入力キーボードから戻ってきた
        if (ServerHub.hwImeActive) { ServerHub.hwImeActive = false; ServerHub.sendAway() }           // 物理キーボード用の IME から戻ってきた
        refreshPanel() // IPが変わっていることがあるので毎回更新
    }

    private fun refreshPanel() {
        val eps = if (ServerHub.server == null) emptyList() else Net.endpoints(ServerHub.port) { main.post { refreshPanel() } }
        // 1行に収める: つながっていれば「スマホ接続中」、まだなら一番使いそうな接続先と番号（全部はアプリで見られる）
        // Wi-Fi と、Tailscale が有効なら短い名前（長い名前・IP はアプリで見られる）
        val shown = listOfNotNull(
            eps.firstOrNull { it.label == "Wi-Fi" },
            eps.firstOrNull { it.label == "Tailscale名" },
        ).ifEmpty { eps.take(1) }
        statusView?.text = when {
            ServerHub.server == null -> "サーバを起動できません: ${ServerHub.error}"
            clientCount > 0 -> "スマホ接続中"
            shown.isEmpty() -> "ネットワークにつながっていません"
            else -> shown.joinToString("   ") { it.url.removePrefix("http://") } + "   番号 ${pairing.code}"
        }
        (dotView?.background?.mutate() as? android.graphics.drawable.GradientDrawable)
            ?.setColor(if (clientCount > 0) 0xFF3FB950.toInt() else 0xFF9AA0A6.toInt())
    }

    // ---- サーバからのイベント（ワーカースレッド） ----

    override fun onClientsChanged(count: Int) {
        main.post {
            clientCount = count
            refreshPanel()
            scheduleFieldPush() // つないだ直後にも今の内容を送る
        }
    }

    override fun onPaired() {
        main.post { refreshPanel() } // 使った番号は作り直されるので表示を更新
    }

    override fun onMessage(json: String) {
        val msg = try { JSONObject(json) } catch (e: Exception) { return }
        main.post { handle(msg) }
    }

    /** スマホで変換中の文字が Aura の欄のどこにあるか（a..b）。変換中でなければ -1 */
    private var compA = -1
    private var compB = -1

    // 変換中の文字の中にカーソルを置く（スマホで変換中にカーソルを動かした時）。末尾ならそのまま
    private fun compCursor(ic: android.view.inputmethod.InputConnection, a: Int, text: String, msg: JSONObject) {
        val c = msg.optInt("c", text.length)
        if (c in 0 until text.length) ic.setSelection(a + c, a + c)
    }

    private fun handle(msg: JSONObject) {
        // 変換中に置き換え以外の操作（キー・カーソル移動など）が来たら、まず確定させる
        if (compA >= 0 && msg.optString("t") in setOf("key", "sel", "voice")) { currentInputConnection?.finishComposingText(); compA = -1 }
        if (msg.optString("t") == "voice") { startVoice(); return }
        val ic = currentInputConnection ?: return
        when (msg.optString("t")) {
            "compose" -> ic.setComposingText(msg.optString("s"), 1)
            "commit" -> {
                val s = msg.optString("s")
                if (s.isEmpty()) ic.setComposingText("", 1).also { ic.finishComposingText() }
                else ic.commitText(s, 1)
            }
            "key" -> {
                ic.finishComposingText()
                when (msg.optString("k")) {
                    "Backspace" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                    "Delete" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_FORWARD_DEL)
                    "Enter" -> enter()
                    "Tab" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_TAB)
                    "Left" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
                    "Right" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
                    "Up" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_UP)
                    "Down" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_DOWN)
                    "Home" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_HOME)
                    "End" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_END)
                    "Escape" -> requestHideSelf(0)
                    // ここから下はカスタムボタン用
                    "Copy" -> ic.performContextMenuAction(android.R.id.copy)
                    "Cut" -> { ic.performContextMenuAction(android.R.id.cut); scheduleFieldPush() }
                    "Paste" -> { ic.performContextMenuAction(android.R.id.paste); scheduleFieldPush() }
                    "SelectAll" -> ic.performContextMenuAction(android.R.id.selectAll)
                    "Text" -> { ic.commitText(msg.optString("s"), 1); scheduleFieldPush() }
                }
            }
            "replace" -> {
                // スマホの欄での編集：Aura の欄の a..b を s に置き換える
                val a = msg.optInt("a", -1); val b = msg.optInt("b", a)
                if (a < 0) return
                if (DEBUG_SYNC) Log.d(TAG, "replace a=$a b=$b s=${msg.optString("s")} selStart=$selStart")
                // 調査用: 打った文字は出さず、位置と長さだけ
                if (DEBUG_SHAPE) Log.d(TAG, "rep a=$a b=$b len=${msg.optString("s").length} comp=${msg.optBoolean("comp")} c=${msg.optInt("c", -1)} sel=$selStart..$selEnd compA=$compA compB=$compB")
                val text = msg.optString("s")
                val comp = msg.optBoolean("comp")
                ic.beginBatchEdit()
                if (compA >= 0 && a == compA && b == compB) {
                    // スマホで変換中の続き: 変換中の範囲をそのまま差し替える
                    ic.setComposingText(text, 1)
                    if (comp && text.isNotEmpty()) { compB = a + text.length; compCursor(ic, a, text, msg) } else { ic.finishComposingText(); compA = -1 }
                    ic.endBatchEdit()
                    scheduleFieldPush()
                    return
                }
                ic.finishComposingText(); compA = -1
                // カーソルの直前の書き換え（普通の入力・⌫・変換の確定）は、カーソルを動かさずに
                // 「消す → 変換中の文字 → 確定」で入れる。カーソル移動を挟むと、変換の確定が
                // 抜け落ちる欄がある。それ以外（離れた所の書き換え）は範囲を選んでから置き換える
                if (selStart == selEnd && selStart == b) {
                    if (b > a) ic.deleteSurroundingText(b - a, 0)
                } else {
                    ic.setSelection(a, b)
                }
                if (text.isNotEmpty()) {
                    // ふつうのキーボードと同じく「変換中の文字 → 確定」の形で入れる。
                    // Web の書き込み欄（ブラウザの X = Draft.js など）は、いきなり確定文字が入ると
                    // 欄を作り直してしまい、ブラウザが入力のつながりを切る（そのあと何も入らない）
                    ic.setComposingText(text, 1)
                    // スマホで変換中なら確定せずに残す（Aura の欄でも下線つきの「変換中」に見える）
                    if (comp) { compA = a; compB = a + text.length; compCursor(ic, a, text, msg) } else ic.finishComposingText()
                } else if (!(selStart == selEnd && selStart == b)) {
                    ic.commitText("", 1)
                }
                ic.endBatchEdit()
                scheduleFieldPush() // 反映後の状態を必ず送り返す（onUpdateSelection が来ないアプリ対策）
            }
            "sel" -> {
                // スマホで表示中の文字をタップ → その位置へカーソル（a..b なら範囲選択）
                val a = msg.optInt("a", -1); val b = msg.optInt("b", a)
                if (DEBUG_SHAPE) Log.d(TAG, "sel a=$a b=$b cur=$selStart..$selEnd")
                if (a >= 0) { ic.finishComposingText(); ic.setSelection(a, b) }
            }
            "ping" -> Unit
            "fack" -> {
                val q = msg.optInt("seq"); val at = fieldSentAt[q]
                if (at != null) Log.d(TAG, "fack seq=$q total=${android.os.SystemClock.uptimeMillis() - at}ms phoneWait=${msg.optInt("wait")}ms")
            }
            // スマホの目のマーク: パスワード欄の中身を見せる／伏せる（欄が変わると伏せる状態に戻る）
            "reveal" -> { revealPassword = msg.optBoolean("on"); scheduleFieldPush() }
        }
    }

    // ---- 音声入力（この IME の中で端末標準の音声認識を使う） ----
    private val voice by lazy {
        VoiceInput(this,
            onPartial = { t -> currentInputConnection?.setComposingText(t, 1) },
            onFinal = { t ->
                val ic = currentInputConnection
                if (t.isEmpty()) ic?.setComposingText("", 1)
                ic?.commitText(t, 1)
            },
            onState = { st, msg ->
                main.post { updateMic() }
                ServerHub.broadcast(JSONObject().put("t", "voice").put("state", st).apply { if (msg != null) put("msg", msg) }.toString())
            })
    }

    /** 入力中のアプリの表示名（取れなければパッケージ名） */
    private val labelCache = HashMap<String, String>()
    private fun appLabel(pkg: String?): String {
        if (pkg.isNullOrEmpty()) return ""
        return labelCache.getOrPut(pkg) {
            runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        }
    }

    /** 聞き取り中はマイクを赤くする */
    private fun updateMic() {
        val on = voiceStarted && voice.listening
        micView?.setColorFilter(if (on) 0xFFFF6B6B.toInt() else 0xFFE8EAED.toInt())
        micView?.contentDescription = if (on) "音声入力を確定" else "音声入力"
    }
    private var voiceStarted = false

    /**
     * 物理キーボードで文字を打ったら、かな漢字変換のできる IME（Gboard 優先）に切り替える。
     * この IME は変換を持たないので、そのままだと物理キーボードは英字しか打てない。
     * 切り替えた最初の1キーは捨てる（英字で入ってしまうため）。スマホの「戻す」で Shizuku 経由で戻る
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isHardwareTyping(event) && currentInputConnection != null && switchToHardwareIme()) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun isHardwareTyping(e: KeyEvent): Boolean {
        val dev = e.device ?: return false
        if (dev.isVirtual || e.deviceId == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) return false // adb / Shizuku からのキー
        if (dev.keyboardType != android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC) return false
        if (!(e.hasNoModifiers() || e.hasModifiers(KeyEvent.META_SHIFT_ON))) return false             // Ctrl/Alt/Meta のショートカットはそのまま
        return e.isPrintingKey || e.keyCode == KeyEvent.KEYCODE_SPACE
    }

    private fun switchToHardwareIme(): Boolean {
        val imm = getSystemService(InputMethodManager::class.java)
        // 音声入力専用の IME（Google の音声入力など）は除く
        val others = imm.enabledInputMethodList.filter { im ->
            im.packageName != packageName &&
                !(im.subtypeCount > 0 && (0 until im.subtypeCount).all { im.getSubtypeAt(it).mode == "voice" })
        }
        val target = others.firstOrNull { it.packageName == "com.google.android.inputmethod.latin" } ?: others.firstOrNull() ?: return false
        Log.i(TAG, "hardware key -> switch to ${target.id}")
        ServerHub.hwImeActive = true
        ServerHub.sendAway()
        if (android.os.Build.VERSION.SDK_INT >= 28) switchInputMethod(target.id)
        else @Suppress("DEPRECATION") imm.setInputMethod(window.window!!.attributes.token, target.id)
        return true
    }

    /**
     * 🎤 の動き。
     * VOICE_VIA_IME = true: Google の音声入力キーボードに一時的に切り替える（途切れずに聞き続ける）。
     *   切り替え中はこの IME が外れるので、スマホの 🎤 をもう一度押すと Shizuku 経由で `ime set` してこの IME に戻す。
     * false: この IME の中で標準の音声認識（区切りごとに開き直すので少し途切れる）。
     */
    private fun startVoice() {
        if (VOICE_VIA_IME) {
            if (ServerHub.voiceImeActive) { restoreFromVoiceIme(); return }
            if (currentInputConnection == null) { voiceError("Aura で入力欄を選んでください"); return }
            val imm = getSystemService(InputMethodManager::class.java)
            val v = imm.enabledInputMethodList.firstOrNull { im ->
                im.packageName != packageName && (0 until im.subtypeCount).any { im.getSubtypeAt(it).mode == "voice" }
            } ?: run { voiceError("音声入力キーボードが有効になっていません"); return }
            val sub = (0 until v.subtypeCount).map { v.getSubtypeAt(it) }.firstOrNull { it.mode == "voice" }
            Log.i(TAG, "switch to voice IME ${v.id}")
            ServerHub.voiceImeActive = true
            broadcastVoice("listening")
            if (android.os.Build.VERSION.SDK_INT >= 28) switchInputMethod(v.id, sub)
            else @Suppress("DEPRECATION") imm.setInputMethod(window.window!!.attributes.token, v.id)
            return
        }
        voiceStarted = true
        if (currentInputConnection == null) { voiceError("Aura で入力欄を選んでください"); return }
        voice.toggle()
    }


    /** 音声入力キーボードからこの IME に戻す（この IME は外れているので、adb 権限の Shizuku 側で `ime set`） */
    private fun restoreFromVoiceIme() = ServerHub.restoreFromVoiceIme()

    private fun broadcastVoice(state: String) = ServerHub.broadcast(JSONObject().put("t", "voice").put("state", state)
        .put("via", if (VOICE_VIA_IME) "ime" else "inline").toString())
    private fun voiceError(msg: String) = ServerHub.broadcast(JSONObject().put("t", "voice").put("state", "error").put("msg", msg).toString())

    /** 1行入力なら「検索/送信/次へ」等のアクション、複数行なら改行。 */
    private fun enter() {
        val ei = currentInputEditorInfo
        val multiLine = ei != null && (ei.inputType and EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val noAction = ei == null || (ei.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (multiLine || noAction || !sendDefaultEditorAction(true)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    companion object {
        /** 入力欄に入った・外れたの記録（打った文字は出ない）。フォーカスが外れる件の調査用 */
        private const val DEBUG_FOCUS = true
        private const val DEBUG_SHAPE = false // 調査用: 同期の位置と長さだけのログ（文字は出さない）
        private const val DEBUG_SYNC = false // true にすると同期のログ（打った文字も出る）
        private const val FIELD_CHARS = 2000
        private const val TAG = "AuraIME"
        private const val VOICE_VIA_IME = true
    }
}
