package dev.smartaura.ime

import android.view.KeyEvent
import kotlin.system.exitProcess

/**
 * Shizuku が shell 権限の別プロセスで起動するサービス。
 * /dev/uhid に仮想マウスを作り、アプリから来た動きをそのまま流す。
 */
class MouseUserService : IMouseService.Stub() {
    private val mouse = UhidMouse()
    @Volatile private var keyboard: UhidKeyboard? = null

    override fun setKeyboard(on: Boolean) {
        synchronized(this) {
            if (on && keyboard == null) keyboard = runCatching { UhidKeyboard() }.getOrNull()
            if (!on) { runCatching { keyboard?.close() }; keyboard = null }
        }
    }

    override fun report(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        synchronized(mouse) {
            var rx = dx; var ry = dy; var rw = wheel
            do {
                val sx = rx.coerceIn(-127, 127); val sy = ry.coerceIn(-127, 127); val sw = rw.coerceIn(-127, 127)
                mouse.report(buttons, sx, sy, sw)
                rx -= sx; ry -= sy; rw -= sw
            } while (rx != 0 || ry != 0 || rw != 0)
        }
    }

    override fun keyevent(keycode: Int) {
        // shell 権限なので input コマンドで戻る・ホームなどを送れる
        // 負の値は組み合わせキー（Aura のショートカット一覧で確認したもの）
        // 仮想キーボードがつながっていれば、組み合わせキーはそこから送る（本物のキーボードから押したのと同じ扱い）
        val kb = keyboard
        val hid = HID_COMBOS[keycode]
        if (kb != null && hid != null) { runCatching { kb.tap(hid.first, hid.second) }.onSuccess { return } }
        val combo = COMBOS[keycode]
        val cmd = when {
            keycode == RESTORE_IME -> arrayOf("ime", "set", "dev.smartaura.ime/.AuraInputService") // 音声入力キーボードからこの IME に戻す
            combo != null -> arrayOf("input", "keycombination", *combo)
            else -> arrayOf("input", "keyevent", keycode.toString())
        }
        Runtime.getRuntime().exec(cmd)
    }

    // カスタムボタンの組み合わせキー。
    // input コマンドのキーは「本物のキーボードではない」と無視するアプリ（Claude の Ctrl+D など）があるので、
    // 設定で仮想の物理キーボードをオンにしている時はそこから押す（一時的に作るとちらつくのでしない）
    override fun combo(mods: Int, keycode: Int) {
        val kb = keyboard; val usage = hidUsage(keycode)
        if (kb != null && usage != 0 && runCatching { kb.tap(mods and 15, usage) }.isSuccess) return
        val m = MODS.filter { (bit, _) -> mods and bit != 0 }.map { it.second.toString() }
        val cmd = if (m.isEmpty()) listOf("input", "keyevent", keycode.toString())
            else listOf("input", "keycombination") + m + keycode.toString()
        Runtime.getRuntime().exec(cmd.toTypedArray())
    }

    /** Android のキー番号 → HID のキー番号（0 = 対応なし。音量などは input で送る） */
    private fun hidUsage(c: Int): Int = when (c) {
        in 29..54 -> 0x04 + c - 29            // A–Z
        in 8..16 -> 0x1E + c - 8              // 1–9
        7 -> 0x27                             // 0
        in 131..142 -> 0x3A + c - 131         // F1–F12
        66 -> 0x28; 111 -> 0x29; 67 -> 0x2A; 61 -> 0x2B; 62 -> 0x2C; 69 -> 0x2D; 70 -> 0x2E
        55 -> 0x36; 56 -> 0x37; 76 -> 0x38
        122 -> 0x4A; 92 -> 0x4B; 112 -> 0x4C; 123 -> 0x4D; 93 -> 0x4E
        22 -> 0x4F; 21 -> 0x50; 20 -> 0x51; 19 -> 0x52
        else -> 0
    }

    override fun destroy() {
        runCatching { keyboard?.close() }
        runCatching { mouse.close() }
        exitProcess(0)
    }

    companion object {
        const val SHORTCUTS = -1   // Meta + /   キーボードショートカット一覧
        const val VOICE_INPUT = -2 // Alt + D    音声入力にアクセス
        const val RECENTER = -3    // Meta + R   中心を再設定
        const val RESTORE_IME = -10 // ime set（この IME に戻す）
        private val MODS = listOf(1 to KeyEvent.KEYCODE_CTRL_LEFT, 2 to KeyEvent.KEYCODE_SHIFT_LEFT,
            4 to KeyEvent.KEYCODE_ALT_LEFT, 8 to KeyEvent.KEYCODE_META_LEFT)
        private val HID_COMBOS = mapOf(
            SHORTCUTS to (UhidKeyboard.MOD_META to UhidKeyboard.KEY_SLASH),
            VOICE_INPUT to (UhidKeyboard.MOD_ALT to UhidKeyboard.KEY_D),
            RECENTER to (UhidKeyboard.MOD_META to UhidKeyboard.KEY_R),
        )
        private val COMBOS = mapOf(
            SHORTCUTS to arrayOf("KEYCODE_META_LEFT", "KEYCODE_SLASH"),
            VOICE_INPUT to arrayOf("KEYCODE_ALT_LEFT", "KEYCODE_D"),
            RECENTER to arrayOf("KEYCODE_META_LEFT", "KEYCODE_R"),
        )
    }
}
