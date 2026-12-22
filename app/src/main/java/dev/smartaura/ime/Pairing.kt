package dev.smartaura.ime

import android.content.Context
import java.security.SecureRandom

/**
 * 4桁番号によるペアリング。
 * Aura に出ている番号をスマホで入れると、その端末専用の合言葉(token)を発行して保存する。
 * 番号は5回間違えると作り直す（総当たり対策）。
 */
class Pairing private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
    private val rnd = SecureRandom()

    @Volatile var code: String = newCode()
        private set
    private var failures = 0

    @Synchronized
    fun tryPair(input: String?): String? {
        if (input == null || input.trim() != code) {
            if (++failures >= 5) { code = newCode(); failures = 0 }
            return null
        }
        val token = (1..24).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("")
        val set = tokens() + token
        prefs.edit().putStringSet(KEY, set).apply()
        code = newCode() // 一度使った番号は使えなくする
        failures = 0
        return token
    }

    fun isPaired(token: String?): Boolean = token != null && token in tokens()

    // ---- 別の住所（Tailscale ⇄ LAN）へ移るときの使い捨ての合言葉 ----
    // ブラウザは住所ごとに保存場所が分かれるので、移った先で番号を入れ直さずに済むよう、
    // 60秒だけ有効・1回きりの引き継ぎ番号を渡す
    private val handoffs = HashMap<String, Pair<String, Long>>()

    @Synchronized
    fun issueHandoff(token: String?): String? {
        if (!isPaired(token)) return null
        val now = System.currentTimeMillis()
        handoffs.entries.removeAll { it.value.second < now }
        val h = (1..16).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("")
        handoffs[h] = token!! to now + 60_000
        return h
    }

    @Synchronized
    fun redeemHandoff(h: String?): String? {
        val e = handoffs.remove(h ?: return null) ?: return null
        return if (e.second >= System.currentTimeMillis() && isPaired(e.first)) e.first else null
    }

    fun pairedCount(): Int = tokens().size

    fun forgetAll() = prefs.edit().remove(KEY).apply()

    private fun tokens(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty()

    private fun newCode() = "%04d".format(rnd.nextInt(10000))

    companion object {
        @Volatile private var instance: Pairing? = null
        /** IMEと設定画面で同じ番号を見せるため、プロセス内で1つだけ */
        fun get(context: Context): Pairing =
            instance ?: synchronized(this) { instance ?: Pairing(context.applicationContext).also { instance = it } }

        private const val KEY = "tokens"
        private const val ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    }
}
