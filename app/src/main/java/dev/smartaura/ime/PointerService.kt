package dev.smartaura.ime

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 常駐用のユーザー補助サービス（窓も重ね描きも出さない）。
 * キーボードを出していない時でも Webサーバと仮想マウスを動かし続けるためだけにある。
 * 実際のマウス操作は MouseBridge（Shizuku 上の仮想マウス）が行う。
 */
class PointerService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        ServerHub.acquire(this, "pointer")
        MouseBridge.start()
        Log.i(TAG, "keep-alive service connected")
    }

    override fun onDestroy() {
        ServerHub.release("pointer")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object { private const val TAG = "PointerService" }
}
