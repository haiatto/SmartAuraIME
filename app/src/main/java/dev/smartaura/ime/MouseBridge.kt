package dev.smartaura.ime

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * スマホのタッチパッド操作を、Shizuku 上の仮想マウスに流す。
 * Shizuku が動いていて、このアプリに許可が出ていればつながる。
 */
object MouseBridge {
    private const val TAG = "MouseBridge"
    const val PERMISSION_CODE = 4765

    @Volatile var service: IMouseService? = null; private set
    @Volatile var status: String = "未接続"; private set
    @Volatile var onStatus: (() -> Unit)? = null

    private val thread = HandlerThread("mouse").apply { start() }
    private val h = Handler(thread.looper)
    private var buttons = 0
    private var started = false

    // 「物理キーボードとして送る」は Aura 側に1つだけ持つ。スマホのページは住所ごとに設定が分かれるので、
    // 開き直すたびにページの設定を送ると、オンとオフが交互に届いて仮想キーボードが付いたり外れたりする
    @Volatile var prefs: android.content.SharedPreferences? = null
    val kbdOn get() = prefs?.getBoolean("kbdDev", true) ?: true // 最初はオン（効くアプリが多い）

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, MouseUserService::class.java.name))
            .daemon(false).processNameSuffix("mouse").debuggable(BuildConfig.DEBUG).version(BuildConfig.VERSION_CODE)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = binder?.takeIf { it.pingBinder() }?.let { IMouseService.Stub.asInterface(it) }
            service?.let { s -> if (kbdOn) runCatching { s.setKeyboard(true) } }
            setStatus(if (service != null) "接続中" else "接続失敗")
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null; setStatus("切断") }
    }

    private fun setStatus(s: String) { status = s; Log.i(TAG, s); onStatus?.invoke() }

    /** 何度呼んでもよい。Shizuku の準備ができ次第つなぐ。 */
    fun start() {
        if (started) { tryBind(); return }
        started = true
        Shizuku.addBinderReceivedListenerSticky { tryBind() }
        Shizuku.addBinderDeadListener { service = null; setStatus("Shizuku が止まりました") }
        Shizuku.addRequestPermissionResultListener { code, result ->
            if (code == PERMISSION_CODE && result == PackageManager.PERMISSION_GRANTED) tryBind()
            else if (code == PERMISSION_CODE) setStatus("Shizuku の許可がありません")
        }
    }

    fun tryBind() {
        if (service != null) return
        if (!Shizuku.pingBinder()) { setStatus("Shizuku が動いていません"); return }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            setStatus("Shizuku の許可待ち")
            Shizuku.requestPermission(PERMISSION_CODE)
            return
        }
        runCatching { Shizuku.bindUserService(args, conn) }.onFailure { setStatus("起動失敗: ${it.message}") }
    }

    val available get() = service != null

    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    /** スマホの案内用: ok / none（入っていない）/ stopped（動いていない）/ perm（許可がまだ） */
    fun shizukuState(ctx: android.content.Context): String = when {
        service != null -> "ok"
        runCatching { ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0) }.isFailure -> "none"
        !Shizuku.pingBinder() -> "stopped"
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> "perm"
        else -> "stopped"
    }

    /** スマホのタッチパッドの案内ボタン: 状態に合わせて、Aura でストア / Shizuku / 許可の画面を開く */
    fun openShizuku(ctx: android.content.Context) {
        val state = shizukuState(ctx)
        Log.i(TAG, "openShizuku: $state")
        fun go(i: android.content.Intent) = runCatching { ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        when (state) {
            "none" -> go(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$SHIZUKU_PKG"))) ||
                go(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$SHIZUKU_PKG")))
            "perm" -> {
                // 一度「拒否」されていると許可の画面は出ないので、Shizuku のアプリ（許可したアプリの一覧がある）を開く
                if (Shizuku.shouldShowRequestPermissionRationale()) ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)?.let { go(it) }
                else Shizuku.requestPermission(PERMISSION_CODE)
            }
            "stopped" -> ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)?.let { go(it) }
        }
        start()
    }

    // ---- スマホからの操作 ----
    // 動きはすぐ送らず、溜めて 8ms ごとに少しずつ流す。
    // ・ネットワークで届く間隔がばらついても、カーソルは一定の速さで滑らかに動く
    // ・小数点以下の端数も捨てずに持ち越す（ゆっくり動かした時のカクつき対策）
    private var pendX = 0.0
    private var pendY = 0.0
    private var restX = 0.0
    private var restY = 0.0
    private var ticking = false
    private val tick = object : Runnable {
        override fun run() {
            val s = service ?: run { ticking = false; return }
            // 溜まった分の半分ずつ（小さければ全部）流す → 2〜3コマで追いつく
            val takeX = if (Math.abs(pendX) < 2) pendX else pendX * 0.5
            val takeY = if (Math.abs(pendY) < 2) pendY else pendY * 0.5
            pendX -= takeX; pendY -= takeY
            restX += takeX; restY += takeY
            val ix = restX.toInt(); val iy = restY.toInt()
            restX -= ix; restY -= iy
            if (ix != 0 || iy != 0) safe { s.report(buttons, ix, iy, 0) }
            if (Math.abs(pendX) > 0.01 || Math.abs(pendY) > 0.01) h.postDelayed(this, 8) else ticking = false
        }
    }

    // スクロール: ホイールは1目盛り単位でしか回せないので、端数は持ち越し、複数目盛りは1つずつ時間をずらして流す
    private var pendWheel = 0.0
    private var wheelTicking = false
    private val wheelTick = object : Runnable {
        override fun run() {
            val s = service ?: run { wheelTicking = false; pendWheel = 0.0; return }
            val whole = pendWheel.toInt()
            if (whole == 0) { wheelTicking = false; return }
            // 普段は1目盛りずつ。速くなぞって溜まった時だけ多めに流して遅れないようにする
            val n = if (Math.abs(whole) <= 3) Integer.signum(whole) else whole / 3
            pendWheel -= n
            safe { s.report(buttons, 0, 0, n) }
            h.postDelayed(this, 16)
        }
    }

    private fun scroll(dy: Double) {
        if (dy * pendWheel < 0) pendWheel = 0.0 // 向きを変えたら残りは捨てる
        pendWheel += dy / SCROLL_STEP
        if (!wheelTicking) { wheelTicking = true; h.post(wheelTick) }
    }

    fun handle(m: JSONObject) {
        if (service == null) return
        h.post {
            val s = service ?: return@post
            if (m.optString("op") == "move") {
                pendX += m.optDouble("dx") * SPEED; pendY += m.optDouble("dy") * SPEED
                if (!ticking) { ticking = true; h.post(tick) }
            } else if (m.optString("op") == "scroll") {
                scroll(m.optDouble("dy")) // 指を上へ動かす → 下へスクロール（スマホと同じ向き）
            } else {
                flushMove(s) // クリックなどは、溜まった動きを出し切ってから
                safe { apply(s, m) }
            }
        }
    }

    private fun flushMove(s: IMouseService) {
        h.removeCallbacks(tick); ticking = false
        val ix = (pendX + restX).toInt(); val iy = (pendY + restY).toInt()
        pendX = 0.0; pendY = 0.0; restX = 0.0; restY = 0.0
        if (ix != 0 || iy != 0) safe { s.report(buttons, ix, iy, 0) }
    }

    private inline fun safe(f: () -> Unit) {
        try { f() } catch (e: Exception) { Log.w(TAG, "mouse error", e); service = null; setStatus("切断"); tryBind() }
    }

    private fun apply(s: IMouseService, m: JSONObject) {
        when (m.optString("op")) {
            "tap" -> { s.report(buttons or 1, 0, 0, 0); Thread.sleep(30); s.report(buttons, 0, 0, 0) }
            "right" -> { s.report(buttons or 2, 0, 0, 0); Thread.sleep(30); s.report(buttons, 0, 0, 0) }
            "long" -> { s.report(buttons or 1, 0, 0, 0); Thread.sleep(650); s.report(buttons, 0, 0, 0) }
            "down" -> { buttons = buttons or 1; s.report(buttons, 0, 0, 0) }
            "up" -> { buttons = buttons and 1.inv(); s.report(buttons, 0, 0, 0) }
            // スマホの「左・中・右」キー: 押している間だけそのボタンを押したまま（1=左, 2=右, 4=中）
            "btn" -> {
                val b = m.optInt("b") and 7
                buttons = if (m.optBoolean("down")) buttons or b else buttons and b.inv()
                s.report(buttons, 0, 0, 0)
            }
            "drag" -> { buttons = if (m.optString("phase") == "start") 1 else 0; s.report(buttons, 0, 0, 0) }
            "back" -> s.keyevent(KeyEvent.KEYCODE_BACK)
            "home" -> s.keyevent(KeyEvent.KEYCODE_HOME)
            "del" -> s.keyevent(KeyEvent.KEYCODE_DEL) // 音声入力中など、この IME が外れている間の ⌫
            "apps" -> s.keyevent(KeyEvent.KEYCODE_ALL_APPS) // XR ではホームキーは全部の窓を片付けてしまうので、アプリ一覧を出す
            "recents" -> s.keyevent(KeyEvent.KEYCODE_APP_SWITCH)
            "voice" -> s.keyevent(MouseUserService.VOICE_INPUT) // Alt + D （Aura の音声入力）
            "recenter" -> s.keyevent(MouseUserService.RECENTER) // Meta + R （中心を再設定）
            "combo" -> { val c = m.optInt("c"); if (c in 1..400) s.combo(m.optInt("m") and 15, c) } // カスタムボタン
            "restoreIme" -> s.keyevent(MouseUserService.RESTORE_IME)
            "kbdDev" -> {
                // ⚙ で切り替えた時だけ受ける。前の版のページ（読み込み直していないタブ）は、つながるたびに
                // 自分の住所の古い設定を送ってくるので、それで勝手にオフにならないようにする
                if (!m.optBoolean("user")) { ServerHub.sendCaps(); return }
                val on = m.optBoolean("on")
                if (on != kbdOn) { prefs?.edit()?.putBoolean("kbdDev", on)?.apply(); s.setKeyboard(on) }
                ServerHub.sendCaps()
            }
            "shortcuts" -> s.keyevent(MouseUserService.SHORTCUTS) // Meta + / （ショートカット一覧）
        }
    }

    private const val SPEED = 1.5
    private const val SCROLL_STEP = 45.0
}
