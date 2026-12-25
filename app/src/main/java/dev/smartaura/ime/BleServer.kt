package dev.smartaura.ime

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Wi-Fi の代わりに Bluetooth LE で、WebSocket と同じ JSON をやり取りする口（試験）。
 *  RX: スマホ → Aura（書き込み）   TX: Aura → スマホ（通知）
 * ・RX も TX の購読も「暗号化された接続」だけに許す。初回は OS のペアリング確認が出る
 * ・その上で、Wi-Fi と同じ合言葉(token)か4桁番号を確かめるまで、入力は一切受け付けない
 * ・1回に送れる量が小さいので分割する。各かたまりの先頭1バイトが 1 なら、そこで1通の終わり
 * 中身の状態はすべて専用スレッド(h)だけで触る。
 */
@SuppressLint("MissingPermission") // start() で許可を確かめてから使う
class BleServer(
    private val context: Context,
    private val pairing: Pairing,
    private val listener: RemoteServer.Listener,
) {
    @Volatile var status = "準備中"; private set

    private val thread = HandlerThread("ble").apply { start() }
    private val h = Handler(thread.looper)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var gatt: BluetoothGattServer? = null
    private var tx: BluetoothGattCharacteristic? = null
    private val peers = HashMap<String, Peer>()
    private val relinked = HashSet<String>()

    private class Peer(val dev: BluetoothDevice) {
        var mtu = 23
        var subscribed = false
        var authed = false
        val rx = ByteArrayOutputStream()
        val queue = ArrayDeque<Pair<String, ByteArray>>() // 種類, 本文
        var current: ByteArray? = null
        var pos = 0
        var sending = false
        var sentAt = 0L
    }

    private val btState = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> h.post { open() }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> h.post { close(); status = "Bluetooth がオフです" }
            }
        }
    }

    fun start() {
        context.registerReceiver(btState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        h.post { open() }
    }

    fun stop() {
        runCatching { context.unregisterReceiver(btState) }
        h.post { close(); thread.quitSafely() }
    }

    /** 確認の済んだスマホ全部へ送る */
    fun broadcast(json: String) {
        h.post { peers.values.forEach { if (it.authed) enqueue(it, json) } }
    }

    private fun open() {
        if (gatt != null) return
        if (!allowed(context)) { status = "Bluetooth の許可がありません"; return }
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) { status = "Bluetooth がオフです"; return }
        if (adapter.bluetoothLeAdvertiser == null) { status = "この機器は BLE の待ち受けに対応していません"; return }
        val g = manager.openGattServer(context, callback) ?: run { status = "BLE を開けませんでした"; return }
        val rx = BluetoothGattCharacteristic(RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED)
        val t = BluetoothGattCharacteristic(TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED)
        t.addDescriptor(BluetoothGattDescriptor(CCCD,
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED))
        val s = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        s.addCharacteristic(rx); s.addCharacteristic(t)
        gatt = g; tx = t
        g.addService(s) // 登録が済んだら onServiceAdded で電波を出す
    }

    private fun close() {
        runCatching { manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertise) }
        runCatching { gatt?.close() }
        gatt = null; tx = null
        peers.clear(); notifyCount()
    }

    private fun advertise() {
        val adv = manager?.adapter?.bluetoothLeAdvertiser ?: return
        runCatching { adv.stopAdvertising(advertise) }
        adv.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setConnectable(true).setTimeout(0).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build(),
            AdvertiseData.Builder().setIncludeDeviceName(true).build(), // 選ぶ画面に出る名前
            advertise)
    }

    private val advertise = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) { status = "待ち受け中"; Log.i(TAG, "advertising") }
        override fun onStartFailure(code: Int) {
            if (code == ADVERTISE_FAILED_ALREADY_STARTED) return
            status = "待ち受けを始められません（$code）"; Log.w(TAG, "advertise failed $code")
        }
    }

    // ---- Bluetooth からの知らせ（バインダースレッド → h へ） ----
    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(result: Int, service: BluetoothGattService?) {
            h.post { if (result == BluetoothGatt.GATT_SUCCESS) advertise() else status = "BLE の準備に失敗しました（$result）" }
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, result: Int, state: Int) {
            h.post {
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (dev.address !in peers) peers[dev.address] = Peer(dev)
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    val p = peers.remove(dev.address)
                    if (p?.authed == true) { Log.i(TAG, "disconnected $result"); notifyCount() }
                    if (p != null && gatt != null) advertise()
                }
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, mtu: Int) { h.post { peer(dev).mtu = mtu } }

        override fun onDescriptorReadRequest(dev: BluetoothDevice, id: Int, offset: Int, d: BluetoothGattDescriptor) {
            h.post { gatt?.sendResponse(dev, id, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(if (peer(dev).subscribed) 1 else 0, 0)) }
        }

        override fun onDescriptorWriteRequest(dev: BluetoothDevice, id: Int, d: BluetoothGattDescriptor, prepared: Boolean,
                                              respond: Boolean, offset: Int, value: ByteArray?) {
            val v = value?.copyOf()
            h.post {
                peer(dev).subscribed = v != null && v.isNotEmpty() && v[0].toInt() and 1 != 0
                if (respond) gatt?.sendResponse(dev, id, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onCharacteristicReadRequest(dev: BluetoothDevice, id: Int, offset: Int, c: BluetoothGattCharacteristic) {
            h.post { gatt?.sendResponse(dev, id, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null) }
        }

        override fun onCharacteristicWriteRequest(dev: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic, prepared: Boolean,
                                                  respond: Boolean, offset: Int, value: ByteArray?) {
            val v = value?.copyOf()
            h.post {
                val ok = !prepared && offset == 0 && c.uuid == RX && v != null && v.isNotEmpty()
                if (respond) gatt?.sendResponse(dev, id, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                if (ok) receive(peer(dev), v!!)
            }
        }

        override fun onNotificationSent(dev: BluetoothDevice, result: Int) {
            h.post { peers[dev.address]?.let { it.sending = false; pump(it) } }
        }
    }

    private fun peer(dev: BluetoothDevice) = peers.getOrPut(dev.address) { Peer(dev) }

    private fun receive(p: Peer, v: ByteArray) {
        // 確認が済むまでは短いものしか受けない
        if (p.rx.size() + v.size > if (p.authed) 512 * 1024 else 1024) { p.rx.reset(); drop(p); return }
        p.rx.write(v, 1, v.size - 1)
        if (v[0].toInt() != 1) return
        val text = p.rx.toString("UTF-8"); p.rx.reset()
        // ページがつなぎ直しても、iPhone が電波のつながりを保ったままだと Aura 側では「切れて」いない。
        // 確認済みの相手からでも、名乗り直してきたら必ず返事をする（しないとページが接続中のまま止まる）
        if (!p.authed || text.startsWith("{\"t\":\"auth\"") || text.startsWith("{\"t\":\"pair\"")) { authenticate(p, text); return }
        if (text == "{\"t\":\"ping\"}") { enqueue(p, "{\"t\":\"pong\"}"); return }
        listener.onMessage(text)
    }

    private fun authenticate(p: Peer, text: String) {
        val m = try { JSONObject(text) } catch (e: Exception) { drop(p); return }
        when (m.optString("t")) {
            "auth" -> if (pairing.isPaired(m.optString("d"))) {
                // アプリの更新直後は、前のアプリの時からの接続を引き継ぎ、1回に送れる量が分からず最小になって遅い。
                // 一度だけ切ると、ページが自動でつなぎ直し、量も決め直される
                if (p.mtu == 23 && relinked.add(p.dev.address)) { Log.i(TAG, "relink to renew mtu"); drop(p) } else accept(p)
            } else {
                if (p.authed) { p.authed = false; notifyCount() }
                enqueue(p, "{\"t\":\"authed\",\"ok\":false}")
            }
            "pair" -> {
                val token = pairing.tryPair(m.optString("code"))
                if (token == null) enqueue(p, JSONObject().put("t", "paired").put("error", "番号が違います").toString())
                else { listener.onPaired(); enqueue(p, JSONObject().put("t", "paired").put("token", token).toString()); accept(p) }
            }
        }
    }

    private fun accept(p: Peer) {
        p.queue.clear() // 前の接続あての残りは送らない（送りかけの1通は最後まで送る）
        enqueue(p, JSONObject().put("t", "authed").put("ok", true).put("mtu", p.mtu).toString())
        p.authed = true
        Log.i(TAG, "client ready mtu=${p.mtu}")
        notifyCount()
    }

    private fun drop(p: Peer) { runCatching { gatt?.cancelConnection(p.dev) } }

    private fun notifyCount() = listener.onClientsChanged(peers.values.count { it.authed })

    // ---- 送る（1かたまりごとに onNotificationSent を待つ） ----
    private fun enqueue(p: Peer, json: String) {
        val type = if (json.startsWith("{\"t\":\"field\"")) "field" else ""
        // 入力欄の中身は毎回まるごと送るので、まだ送り始めていない古い分は捨てる
        if (type == "field") p.queue.removeAll { it.first == "field" }
        p.queue.addLast(type to json.toByteArray(Charsets.UTF_8))
        pump(p)
    }

    private fun pump(p: Peer) {
        val g = gatt ?: return; val c = tx ?: return
        // 送った知らせの「送れた」がまれに来ないことがある。1秒来なければ届いたとみなして次へ（止まったままにしない）
        if (p.sending && android.os.SystemClock.uptimeMillis() - p.sentAt < 1000) return
        p.sending = false
        if (!p.subscribed) return
        if (p.current == null) { p.current = p.queue.removeFirstOrNull()?.second ?: return; p.pos = 0 }
        val body = p.current!!
        val n = minOf(body.size - p.pos, minOf(p.mtu - 3, 512) - 1)
        val out = ByteArray(n + 1)
        out[0] = if (p.pos + n >= body.size) 1 else 0
        System.arraycopy(body, p.pos, out, 1, n)
        val ok = if (Build.VERSION.SDK_INT >= 33) g.notifyCharacteristicChanged(p.dev, c, false, out) == 0
        else @Suppress("DEPRECATION") { c.value = out; g.notifyCharacteristicChanged(p.dev, c, false) }
        if (!ok) { h.postDelayed({ if (peers[p.dev.address] === p) pump(p) }, 20); return } // 混んでいる → 少し待って同じ所から
        p.sending = true; p.sentAt = android.os.SystemClock.uptimeMillis()
        p.pos += n
        if (p.pos >= body.size) p.current = null
    }

    companion object {
        private const val TAG = "BleServer"
        val SERVICE: UUID = UUID.fromString("8f1d0001-5c3a-4b7e-9a52-1e6b7c0d4a11")
        private val RX: UUID = UUID.fromString("8f1d0002-5c3a-4b7e-9a52-1e6b7c0d4a11")
        private val TX: UUID = UUID.fromString("8f1d0003-5c3a-4b7e-9a52-1e6b7c0d4a11")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        val permissions: Array<String> =
            if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()
        fun allowed(c: Context) = permissions.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
}
