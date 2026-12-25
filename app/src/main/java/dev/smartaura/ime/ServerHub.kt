package dev.smartaura.ime

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * Webサーバを IME とポインタ（ユーザー補助サービス）で共有する。
 * どちらかが動いていればサーバも動く。両方止まったら止める。
 *   t = "ptr"  → ポインタ（PointerService）
 *   それ以外  → IME（AuraInputService）
 */
object ServerHub : RemoteServer.Listener {
    private const val TAG = "ServerHub"
    private val PORTS = (47650..47659).toList()
    private val TLS_PORTS = (47670..47679).toList()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var server: RemoteServer? = null; private set
    @Volatile var port = 0; private set
    @Volatile var error: String? = null; private set
    @Volatile var clientCount = 0; private set

    @Volatile var ime: RemoteServer.Listener? = null
    init { MouseBridge.onStatus = { sendCaps() } }

    private val users = mutableSetOf<String>()
    private var wifiLock: WifiManager.WifiLock? = null

    @Synchronized
    fun acquire(context: Context, user: String) {
        users += user
        appContext = context.applicationContext
        MouseBridge.prefs = context.applicationContext.getSharedPreferences("opts", Context.MODE_PRIVATE)
        MouseBridge.start()
        startBleIfWanted(context)
        startTlsIfWanted(context)
        if (server != null) return
        if (wifiLock == null) {
            // スマホがつながっている間は Wi-Fi の省電力で通信が詰まらないようにする（カクつき対策）
            wifiLock = context.applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SmartAura:input")
                ?.apply { setReferenceCounted(false) }
        }
        val pairing = Pairing.get(context)
        // 他のアプリがポートを使っていることがあるので、空いている番号を順に試す
        for (p in PORTS) {
            val s = RemoteServer(p, context.applicationContext.assets, pairing, this, Tls.get(context))
            try {
                s.startServer()
                server = s; port = p; error = null
                Log.i(TAG, "server started on port $p by $user")
                return
            } catch (e: Exception) {
                Log.w(TAG, "port $p unavailable: ${e.message}")
                error = e.message
            }
        }
    }

    @Synchronized
    fun release(user: String) {
        users -= user
        if (users.isEmpty()) {
            server?.stop(); server = null; port = 0; clientCount = 0; wsCount = 0
            ble?.stop(); ble = null; bleCount = 0
            stopTls()
            runCatching { wifiLock?.release() }
        }
    }

    fun broadcast(json: String) { server?.broadcast(json); secure?.broadcast(json); ble?.broadcast(json) }

    // ---- Bluetooth LE（設定でオンにしたときだけ待ち受ける） ----
    @Volatile private var ble: BleServer? = null
    @Volatile private var wsCount = 0
    @Volatile private var bleCount = 0
    val bleStatus get() = ble?.status ?: "オフ"
    private fun blePrefs(c: Context) = c.applicationContext.getSharedPreferences("ble", Context.MODE_PRIVATE)
    fun bleWanted(c: Context) = blePrefs(c).getBoolean("on", false)

    @Synchronized
    fun setBle(context: Context, on: Boolean) {
        blePrefs(context).edit().putBoolean("on", on).apply()
        ble?.stop(); ble = null
        if (bleCount != 0) { bleCount = 0; clientsChanged() }
        if (users.isNotEmpty()) startBleIfWanted(context)
    }

    private fun startBleIfWanted(context: Context) {
        if (ble != null || !bleWanted(context) || !BleServer.allowed(context)) return
        val app = context.applicationContext
        ble = BleServer(app, Pairing.get(app), object : RemoteServer.Listener {
            override fun onMessage(json: String) = this@ServerHub.onMessage(json)
            // 数が同じでも伝える（ページの読み込み直しでは数が変わらないが、今の状態を送り直す必要がある）
            override fun onClientsChanged(count: Int) { bleCount = count; clientsChanged() }
            override fun onPaired() = this@ServerHub.onPaired()
        }).also { it.start() }
    }

    // ---- https（設定でオンにしたときだけ。http の口はそのまま残す） ----
    @Volatile private var secure: RemoteServer? = null
    @Volatile var securePort = 0; private set
    @Volatile var tlsStatus = "オフ"; private set
    @Volatile private var wssCount = 0
    private val tlsWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun tlsPrefs(c: Context) = c.applicationContext.getSharedPreferences("tls", Context.MODE_PRIVATE)
    fun tlsWanted(c: Context) = tlsPrefs(c).getBoolean("on", false)

    fun setTls(context: Context, on: Boolean) {
        tlsPrefs(context).edit().putBoolean("on", on).apply()
        synchronized(this) { if (!on) stopTls() else if (users.isNotEmpty()) startTlsIfWanted(context) }
    }

    private fun stopTls() {
        secure?.stop(); secure = null; securePort = 0; tlsStatus = "オフ"
        if (wssCount != 0) { wssCount = 0; clientsChanged() }
    }

    private fun startTlsIfWanted(context: Context) {
        if (secure != null || !tlsWanted(context)) return
        val app = context.applicationContext
        tlsStatus = "準備中"
        tlsWorker.execute { // 鍵作りと名前の問い合わせで少し時間がかかる
            for (p in TLS_PORTS) {
                if (secure != null) return@execute
                val s = RemoteServer(p, app.assets, Pairing.get(app), object : RemoteServer.Listener {
                    override fun onMessage(json: String) = this@ServerHub.onMessage(json)
                    override fun onClientsChanged(count: Int) { wssCount = count; lockWifi(); clientsChanged() }
                    override fun onPaired() = this@ServerHub.onPaired()
                }, Tls.get(app), secure = true)
                try {
                    s.startServer()
                    synchronized(this) {
                        if (users.isEmpty() || !tlsWanted(app)) { s.stop(); return@execute } // 準備中にオフにされた
                        secure = s; securePort = p; tlsStatus = "待ち受け中"
                    }
                    Log.i(TAG, "https started on port $p")
                    return@execute
                } catch (e: Exception) {
                    Log.w(TAG, "https port $p failed", e)
                    tlsStatus = "始められません"
                    if (e !is java.net.BindException) return@execute
                }
            }
        }
    }

    private fun lockWifi() { runCatching { if (wsCount + wssCount > 0) wifiLock?.acquire() else wifiLock?.release() } }

    // ---- カスタムボタン（どのスマホ・どのアドレスから開いても同じになるよう、Aura 側に保存する） ----
    @Volatile private var appContext: Context? = null
    private fun slotPrefs() = appContext?.getSharedPreferences("buttons", Context.MODE_PRIVATE)
    private fun sendSlots() {
        val d = slotPrefs()?.getString("slots", null) ?: "{}"
        broadcast("{\"t\":\"slots\",\"d\":$d}")
    }
    private fun saveSlots(d: JSONObject?) {
        val text = d?.toString() ?: return
        if (text.length > 16 * 1024) return
        slotPrefs()?.edit()?.putString("slots", text)?.apply()
        sendSlots()
    }

    /** スマホのページに「タッチパッドが使えるか」を知らせる */
    fun sendCaps() = broadcast(JSONObject().put("t", "caps")
        .put("pointer", MouseBridge.available).put("mouseStatus", MouseBridge.status).put("kbdDev", MouseBridge.kbdOn)
        .put("shizuku", appContext?.let { MouseBridge.shizukuState(it) } ?: "").toString())

    /** 🎤 で音声入力キーボードに切り替えている間 true。この間この IME は外れている（破棄されることもある）ので、ここで覚えておく */
    @Volatile var voiceImeActive = false

    /** 物理キーボードを打ったので Gboard 等に切り替えている間 true（この IME は外れている） */
    @Volatile var hwImeActive = false

    /** スマホに「いまこの IME が外れているか」を知らせる。mode = "hw"（物理キーボード）か ""（戻った） */
    fun sendAway() = broadcast(JSONObject().put("t", "away").put("mode", if (hwImeActive) "hw" else "").toString())

    /** 音声入力キーボードからこの IME に戻す（adb 権限が要るので Shizuku 側で `ime set`） */
    fun restoreFromVoiceIme() {
        if (!MouseBridge.available) {
            broadcast(JSONObject().put("t", "voice").put("state", "error")
                .put("msg", "戻すには Shizuku が必要です。Aura のキーボード切替で戻してください").toString()); return
        }
        MouseBridge.handle(JSONObject().put("op", "restoreIme"))
    }

    override fun onMessage(json: String) {
        val msg = try { JSONObject(json) } catch (e: Exception) { return }
        // 音声入力キーボードに切り替え中の 🎤 は「戻す」（この時 IME 側は動いていない）
        if (msg.optString("t") == "voice" && voiceImeActive) { restoreFromVoiceIme(); return }
        // 物理キーボード用に Gboard へ切り替え中の「戻す」
        if (msg.optString("t") == "restore") { restoreFromVoiceIme(); return }
        if (msg.optString("t") == "slots") { saveSlots(msg.optJSONObject("d")); return }
        if (msg.optString("t") == "ptr") {
            if (msg.optString("op") == "openShizuku") { appContext?.let { c -> android.os.Handler(android.os.Looper.getMainLooper()).post { MouseBridge.openShizuku(c) } }; return }
            if (MouseBridge.available) MouseBridge.handle(msg) else MouseBridge.tryBind()
        }
        else ime?.onMessage(json)
    }

    override fun onClientsChanged(count: Int) {
        wsCount = count
        lockWifi()
        clientsChanged()
    }

    private fun clientsChanged() {
        clientCount = wsCount + wssCount + bleCount
        sendCaps()
        sendSlots()
        if (hwImeActive) sendAway()
        ime?.onClientsChanged(clientCount)
    }

    override fun onPaired() { ime?.onPaired() }
}
