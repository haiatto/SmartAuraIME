package dev.smartaura.ime

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 設定・接続情報の画面。普通のアプリ窓なので Aura 上で自由に動かせる。
 * IMEのパネル（位置はシステムが決める）の代わりに、ここで URL と番号を確認できる。
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var info: TextView
    private lateinit var bleButton: Button
    private lateinit var tlsButton: Button

    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 音声入力（🎤）用のマイク許可。IME からは許可の画面を出せないので、ここで聞く
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)
        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()
        info = TextView(this).apply { textSize = 20f }
        val back = Button(this).apply {
            // Aura では戻る操作がすぐ出せないので、画面の中に置く。閉じると元のアプリに戻る
            text = "← 戻る"
            textSize = 20f
            setOnClickListener { finish() }
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad)
            addView(info)
            addView(EditText(this@MainActivity).apply {
                hint = "試し打ち用（ここをタップするとIMEが起動します）"
                textSize = 20f
                minLines = 2
            })
            addView(Button(this@MainActivity).apply {
                text = "入力方法の設定を開く"
                setOnClickListener { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
            })
            addView(Button(this@MainActivity).apply {
                text = "キーボードを選ぶ"
                setOnClickListener { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
            })
            bleButton = Button(this@MainActivity).apply {
                setOnClickListener {
                    val on = !ServerHub.bleWanted(this@MainActivity)
                    if (on && !BleServer.allowed(this@MainActivity)) requestPermissions(BleServer.permissions, REQ_BLE)
                    else { ServerHub.setBle(this@MainActivity, on); refresh() }
                }
            }
            addView(bleButton)
            tlsButton = Button(this@MainActivity).apply {
                setOnClickListener { ServerHub.setTls(this@MainActivity, !ServerHub.tlsWanted(this@MainActivity)); refresh() }
            }
            addView(tlsButton)
            addView(Button(this@MainActivity).apply {
                text = "登録したスマホをすべて解除"
                setOnClickListener { Pairing.get(this@MainActivity).forgetAll(); refresh() }
            })
        }
        // 窓が小さくても全部に届くように中身だけスクロールさせ、「戻る」はいつも上に残す
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(back, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(pad, pad / 2, pad, 0) })
            addView(ScrollView(this@MainActivity).apply { isScrollbarFadingEnabled = false; addView(list) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, names, results)
        if (code == REQ_BLE && BleServer.allowed(this)) { ServerHub.setBle(this, true); refresh() }
    }

    override fun onResume() { super.onResume(); main.post(tick) }
    override fun onPause() { main.removeCallbacks(tick); super.onPause() }

    private companion object { const val REQ_BLE = 2 }

    private fun refresh() {
        bleButton.text = if (ServerHub.bleWanted(this)) "Bluetooth 接続（おまけ）: オン（${ServerHub.bleStatus}）" else "Bluetooth 接続（おまけ）: オフ"
        tlsButton.text = if (ServerHub.tlsWanted(this)) "https（暗号化）: オン（${ServerHub.tlsStatus}）" else "https（暗号化）: オフ"
        val port = ServerHub.port
        val pairing = Pairing.get(this)
        val eps = if (port == 0) emptyList() else Net.endpoints(port) { main.post { refresh() } }
        // はじめにやること（済んだものに ✓）
        val enabled = getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith("$packageName/") == true
        val shizuku = when (MouseBridge.shizukuState(this)) {
            "ok" -> "つながっています"
            "none" -> "Shizuku が入っていません"
            "perm" -> "Shizuku の許可がまだです"
            else -> "Shizuku が動いていません"
        }
        val setup = "はじめに\n" +
            "  ${if (enabled) "✓" else "1."} 「入力方法の設定を開く」で Smart Aura IME をオンにする\n" +
            "  ${if (selected) "✓" else "2."} 「キーボードを選ぶ」で Smart Aura IME を選ぶ\n" +
            "  ${if (MouseBridge.available) "✓" else "3."} タッチパッドを使うなら Shizuku（$shizuku）\n\n"
        val connect = when {
            port == 0 -> "サーバは止まっています。どこかの入力欄をタップすると起動します。"
            eps.isEmpty() -> "ネットワークにつながっていません"
            else -> "スマホのブラウザで開く:\n" + eps.joinToString("\n") { "  ${it.label}: ${it.url}" } +
                "\n初めてのスマホの番号: ${pairing.code}\n登録済みのスマホ: ${pairing.pairedCount()}台" +
                "\n\n暗号化したいときは、下の https をオンにして、スマホのページの ⚙ →「https の準備」を一度だけ行ってください。"
        }
        val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        info.text = setup + connect + "\n\nバージョン $ver"
    }
}
