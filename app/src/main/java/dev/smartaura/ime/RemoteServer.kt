package dev.smartaura.ime

import android.content.res.AssetManager
import android.util.Log
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.MIME_PLAINTEXT
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.newFixedLengthResponse
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * IMEに埋め込む小さなHTTP + WebSocketサーバ。
 *  GET  /               -> スマホ用入力ページ（パラメータなし）
 *  POST /pair  {code}   -> Aura に出ている4桁番号が合えば、端末用の合言葉(token)を返す
 *  GET  /check?d=TOKEN  -> その合言葉がまだ有効か
 *  WS   /ws?d=TOKEN     -> 入力イベント(JSON)
 *  GET  /routes?d=TOKEN -> この Aura に届く住所（LAN / Tailscale）
 *  POST /handoff?d=TOKEN -> 別の住所へ移るための使い捨て番号
 *  POST /redeem {h}     -> 使い捨て番号を合言葉に替える（移った先で番号入力なし）
 * 合言葉はスマホのブラウザ(localStorage)に保存されるので、2回目以降は番号入力なし。
 */
class RemoteServer(
    port: Int,
    private val assets: AssetManager,
    private val pairing: Pairing,
    private val listener: Listener,
    private val tls: Tls,
    private val secure: Boolean = false,
) : NanoWSD(port) {

    interface Listener {
        /** 以下はワーカースレッドから呼ばれる */
        fun onMessage(json: String)
        fun onClientsChanged(count: Int)
        fun onPaired()
    }

    private val clients = CopyOnWriteArraySet<Client>()

    /** 全スマホへ送る。送りはつなぎ先ごとの専用スレッドで（1台が詰まっても、ほかの台は待たない） */
    fun broadcast(json: String) { for (c in clients) c.post(json) }

    // 生存確認が届かなくなった接続（画面を消した iPhone の裏のタブ、Wi-Fi の切り替えで切れたのに気づけない接続など）を片付ける。
    // スマホは3秒ごとに ping を送るので、15秒何も来なければ死んだとみなす
    private val reaper = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ws-reaper").apply { isDaemon = true } }.apply {
        scheduleWithFixedDelay({
            val now = android.os.SystemClock.uptimeMillis()
            clients.filter { now - it.lastRx > 15_000 }.forEach { it.drop("idle") }
        }, 5, 5, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** https の接続が成立したか、相手が断ったならその理由（証明書を信頼していない等）を記録する。中身は記録しない */
    override fun createClientHandler(socket: java.net.Socket, input: java.io.InputStream): ClientHandler =
        // 小さな更新をためずにすぐ送る（TCP のまとめ送りで、Aura からの更新が数秒遅れることがあった）
        super.createClientHandler(socket.also { runCatching { it.tcpNoDelay = true } }, if (!secure) input else object : java.io.FilterInputStream(input) {
            private var first = true
            override fun read(b: ByteArray, off: Int, len: Int): Int = try {
                super.read(b, off, len).also { if (first) { first = false; Log.i(TAG, "https connection " + if (it < 0) "closed without data" else "ok") } }
            } catch (e: IOException) {
                if (first) { first = false; Log.w(TAG, "https connection failed: ${e.message} / ${e.cause?.message}") }
                throw e
            }
        })

    override fun serve(session: IHTTPSession): Response {
        // WebSocket は登録済みの端末だけ
        if (session.uri == "/ws" && !pairing.isPaired(session.parameters["d"]?.firstOrNull())) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "not paired")
        }
        return super.serve(session)
    }

    override fun serveHttp(session: IHTTPSession): Response {
        return when {
            session.uri == "/" || session.uri == "/index.html" -> {
                val html = assets.open("index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
                    addHeader("Cache-Control", "no-store")
                }
            }
            session.uri == "/sw.js" -> {
                val js = assets.open("sw.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
                newFixedLengthResponse(Response.Status.OK, "application/javascript; charset=utf-8", js).apply {
                    addHeader("Cache-Control", "no-cache")
                }
            }
            session.uri == "/pair" && session.method == Method.POST -> {
                val body = HashMap<String, String>()
                session.parseBody(body)
                val code = try { JSONObject(body["postData"] ?: "").optString("code") } catch (e: Exception) { "" }
                val token = pairing.tryPair(code)
                if (token == null) {
                    json(Response.Status.FORBIDDEN, JSONObject().put("error", "番号が違います"))
                } else {
                    listener.onPaired()
                    json(Response.Status.OK, JSONObject().put("token", token))
                }
            }
            // 発行元の証明書（公開してよいもの）と、iPhone に登録する手順
            session.uri == "/aura.cer" -> {
                val der = tls.caDer ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "https is off")
                newFixedLengthResponse(Response.Status.OK, "application/x-x509-ca-cert", der.inputStream(), der.size.toLong())
            }
            session.uri == "/cert" -> newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", certPage())
            session.uri == "/routes" -> {
                if (!pairing.isPaired(session.parameters["d"]?.firstOrNull()))
                    return json(Response.Status.FORBIDDEN, JSONObject().put("ok", false))
                val lan = org.json.JSONArray(); val ts = org.json.JSONArray()
                // https で開いているときは、証明書に入っている https の住所だけを返す
                val eps = if (secure) certEndpoints(listeningPort) else Net.endpoints(listeningPort) {}
                eps.forEach { if (it.label.startsWith("Tailscale")) ts.put(it.url) else lan.put(it.url) }
                // 設定の「接続の切り替え」用: http と https の両方の住所（https は証明書に入っているものだけ）
                val all = org.json.JSONArray()
                fun add(kind: String, e: Net.Endpoint) = all.put(JSONObject().put("kind", kind).put("label", e.label).put("url", e.url))
                if (ServerHub.port != 0) Net.endpoints(ServerHub.port) {}.filter { it.label == "Wi-Fi" || it.label == "Tailscale" || it.label == "Tailscale名(長)" }.forEach { add("http", it) }
                if (ServerHub.securePort != 0) certEndpoints(ServerHub.securePort).forEach { add("https", it) }
                json(Response.Status.OK, JSONObject().put("lan", lan).put("ts", ts).put("all", all))
            }
            session.uri == "/handoff" && session.method == Method.POST -> {
                val h = pairing.issueHandoff(session.parameters["d"]?.firstOrNull())
                if (h == null) json(Response.Status.FORBIDDEN, JSONObject().put("ok", false))
                else json(Response.Status.OK, JSONObject().put("h", h))
            }
            session.uri == "/redeem" && session.method == Method.POST -> {
                val body = HashMap<String, String>()
                session.parseBody(body)
                val h = try { JSONObject(body["postData"] ?: "").optString("h") } catch (e: Exception) { "" }
                val token = pairing.redeemHandoff(h)
                if (token == null) json(Response.Status.FORBIDDEN, JSONObject().put("ok", false))
                else json(Response.Status.OK, JSONObject().put("token", token))
            }
            session.uri == "/check" -> {
                val ok = pairing.isPaired(session.parameters["d"]?.firstOrNull())
                json(if (ok) Response.Status.OK else Response.Status.FORBIDDEN, JSONObject().put("ok", ok))
            }
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }
    }

    private fun json(status: Response.Status, o: JSONObject) =
        newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Client(handshake)

    private fun row(url: String) = "<p><b>$url/</b><br><a class=b href='bluefy://open?url=${java.net.URLEncoder.encode("$url/", "UTF-8")}'>Bluefy で開く</a> " +
        "<button class='b c' data-u='$url/'>コピー</button></p>"

    /** 証明書で開ける https の住所。短い名前は証明書に入っていないので出さない。長い名前は、証明書を作った時の名前と同じ時だけ */
    private fun certEndpoints(port: Int) = Net.endpoints(port) {}
        .filter { it.label == "Tailscale" || it.label == "Wi-Fi" || (it.label == "Tailscale名(長)" && it.url == "http://${tls.dnsName}:$port") }
        .sortedBy { listOf("Tailscale名(長)", "Tailscale", "Wi-Fi").indexOf(it.label) }
        .map { it.copy(url = it.url.replace("http:", "https:")) }

    private fun certPage(): String {
        val port = ServerHub.securePort
        val urls = if (port == 0) emptyList() else certEndpoints(port)
            .map { (if (it.label == "Tailscale名(長)") "Tailscale の名前" else if (it.label == "Tailscale") "Tailscale の IP" else "同じ Wi-Fi のとき") to it.url }
        val body = if (tls.caDer == null || urls.isEmpty()) "<p>Aura のアプリ画面で「https（暗号化）」をオンにしてから、読み込み直してください。</p>" else
            "<ol><li><a class=b href=/aura.cer>証明書をダウンロード</a><br>Safari で開いて「許可」" +
            "<li>設定 → 一般 → VPNとデバイス管理 →「Smart Aura IME」→ インストール" +
            "<li>設定 → 一般 → 情報 → いちばん下の証明書信頼設定 →「Smart Aura IME」をオン<br><strong style='color:#f0b72f'>これをオンにするまで Bluefy では開けません</strong>" +
            "<li>Bluefy で開いて、ブックマークする" + row(urls.first().second) + "</ol>" +
            (if (urls.size > 1) "<details><summary>開けないとき（IP で開く）</summary>" + urls.drop(1).joinToString("") { "<p>${it.first}</p>" + row(it.second) } + "</details>" else "")
        return "<!doctype html><html lang=ja><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>" +
            "<title>https の準備</title><style>body{font:17px/1.7 sans-serif;background:#111;color:#eee;padding:16px}li{margin:14px 0}" +
            "b,code{word-break:break-all;user-select:all;-webkit-user-select:all}.b{display:inline-block;background:#2f81f7;color:#fff;padding:8px 16px;border-radius:10px;text-decoration:none}.c{border:0;font:inherit;background:#30363d}</style>" +
            "<p><a href=/ style='color:#58a6ff'>← 入力ページに戻る</a></p><h2>https の準備（1回だけ）</h2>$body" + COPY_JS + "</html>"
    }

    fun startServer() {
        if (secure) makeSecure(tls.serverSocketFactory(), arrayOf("TLSv1.2", "TLSv1.3"))
        // timeout 0: WebSocketを読み取りタイムアウトで切らない
        start(0, false)
    }

    private inner class Client(handshake: IHTTPSession) : WebSocket(handshake) {
        // NanoWSD は1つのフレームを1バイトずつ書く。https ではその1回ずつが別々の暗号の塊になって
        // 細切れに届き、iPhone が受け取りを後回しにしたり、まとめ送り待ちで秒単位で遅れたりする。
        // フレームを丸ごと組み立ててから1回で書く
        private val outField = WebSocket::class.java.getDeclaredField("out").apply { isAccessible = true }
        @Volatile var lastRx = android.os.SystemClock.uptimeMillis()
        private val out = Executors.newSingleThreadExecutor { r -> Thread(r, "ws-send").apply { isDaemon = true } }
        fun post(json: String) {
            runCatching { out.execute { try { send(json) } catch (e: IOException) { drop("send failed") } } }
        }
        /** 一覧から外して閉じる（閉じる処理も送りなので、このつなぎ先のスレッドで） */
        fun drop(why: String) {
            if (!clients.remove(this)) return
            Log.i(TAG, "ws dropped: $why")
            listener.onClientsChanged(clients.size)
            runCatching { out.execute { runCatching { close(WebSocketFrame.CloseCode.GoingAway, why, false) } } }
            out.shutdown()
        }
        @Synchronized override fun sendFrame(frame: WebSocketFrame) {
            val out = outField.get(this) as? java.io.OutputStream ?: return super.sendFrame(frame)
            val buf = java.io.ByteArrayOutputStream(frame.binaryPayload.size + 16)
            frame.write(buf)
            out.write(buf.toByteArray()); out.flush()
        }
        override fun onOpen() {
            clients.add(this)
            listener.onClientsChanged(clients.size)
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            if (clients.remove(this)) listener.onClientsChanged(clients.size)
            out.shutdown()
        }

        override fun onMessage(frame: WebSocketFrame) {
            lastRx = android.os.SystemClock.uptimeMillis()
            val text = frame.textPayload
            if (text == PING) {
                // 生存確認。スマホ側はこれが返ってこないと、つなぎ直す
                post(PONG)
                return
            }
            listener.onMessage(text)
        }

        override fun onPong(pong: WebSocketFrame) {}

        override fun onException(e: IOException) {
            Log.w(TAG, "ws error", e)
            drop("error")
        }
    }

    companion object {
        private const val TAG = "RemoteServer"
        // http のページでは navigator.clipboard が使えないので、昔ながらの方法でコピーする
        private const val COPY_JS = """<script>document.querySelectorAll('.c').forEach(b=>b.onclick=()=>{const i=document.createElement('input');
i.value=b.dataset.u;i.readOnly=true;i.style.cssText='position:fixed;top:0;opacity:0;font-size:16px';document.body.append(i);i.focus();i.setSelectionRange(0,999);
const ok=document.execCommand('copy');i.remove();b.textContent=ok?'コピーしました':'長押しで選んでください';setTimeout(()=>b.textContent='コピー',2000)})</script>"""
        private const val PING = "{\"t\":\"ping\"}"
        private const val PONG = "{\"t\":\"pong\"}"
    }
}
