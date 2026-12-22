package dev.smartaura.ime

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509ExtendedKeyManager

/**
 * https 用の証明書を Aura の中で作る（試験）。
 *  発行元(CA): iPhone に1回だけ登録してもらうもの。秘密鍵は AndroidKeyStore の中で作り、アプリからも取り出せない。
 *              家庭内などの住所(プライベートIP・Tailscale)と、この Aura の Tailscale 名にしか使えない、という制限付き。
 *  サーバー用: 今の住所あてに CA が発行する。鍵はメモリの中だけ。住所が変わったら自動で作り直す（登録し直しは不要）。
 */
class Tls private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("tls", Context.MODE_PRIVATE)
    private val random = SecureRandom()

    private class Leaf(val key: PrivateKey, val chain: Array<X509Certificate>, val hosts: Set<String>, val made: Long)
    private val leaves = ConcurrentHashMap<String, Leaf>()
    private var serial = 0
    @Volatile private var current: String? = null

    /** 登録用の証明書（公開してよいもの）。まだ作っていなければ null */
    val caDer: ByteArray? get() = prefs.getString("ca", null)?.let { Base64.decode(it, Base64.NO_WRAP) }

    /** 証明書に入っている Tailscale の名前 */
    val dnsName: String? get() = prefs.getString("dns", null)

    /** 証明書がなければ作り、https の待ち受けに使う工場を返す。通信(名前の問い合わせ)をするので、別スレッドから呼ぶ */
    @Synchronized
    fun serverSocketFactory(): SSLServerSocketFactory {
        ensureCa()
        ensureLeaf(null)
        return SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager), null, null) }.serverSocketFactory
    }

    private fun caKey(): PrivateKey? = KeyStore.getInstance("AndroidKeyStore").run { load(null); getKey(ALIAS, null) as? PrivateKey }

    private fun ensureCa() {
        val old = caDer?.let { runCatching { parse(it) }.getOrNull() }
        if (old != null && old.notAfter.time > System.currentTimeMillis() + DAY && caKey() != null) return
        val name = Net.tailscaleNameNow()
        val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKeyPair()
        // 使える相手を限る。名前を書かないと「どの名前でも可」になるので、Tailscale 名がなければ実在しない名前を書く
        val dns = name ?: "smart-aura-ime.invalid"
        val permitted = listOf(tlv(0x30, tlv(0x82, dns.toByteArray(Charsets.US_ASCII)))) +
            RANGES.map { (ip, mask) -> tlv(0x30, tlv(0x87, ip4(ip) + ip4(mask))) }
        val ext = tlv(0x30,
            ext("2.5.29.19", true, tlv(0x30, tlv(0x01, byteArrayOf(-1)), tlv(0x02, byteArrayOf(0)))), // CA、その下に CA は作れない
            ext("2.5.29.15", true, tlv(0x03, byteArrayOf(1, 0x06))), // 証明書の署名だけ
            ext("2.5.29.30", true, tlv(0x30, tlv(0xA0, *permitted.toTypedArray()))),
            ext("2.5.29.14", false, tlv(0x04, keyId(pair.public.encoded))))
        val subject = dn("Smart Aura IME (${"%04X".format(random.nextInt(0x10000))})")
        val now = System.currentTimeMillis()
        val der = build(subject, subject, now - DAY, now + 730 * DAY, pair.public.encoded, ext, pair.private)
        prefs.edit().putString("ca", Base64.encodeToString(der, Base64.NO_WRAP)).putString("dns", name).commit()
        leaves.clear(); current = null
        Log.i(TAG, "ca created")
    }

    /** 今の住所（と、いま接続を受けた住所）あてのサーバー証明書の名札を返す */
    @Synchronized
    private fun ensureLeaf(local: String?): String {
        val hosts = (Net.serverIps() + listOfNotNull(local)).filter(::allowedIp).toSortedSet()
        current?.let { a -> leaves[a]?.let { if (it.hosts == hosts && System.currentTimeMillis() - it.made < 30 * DAY) return a } }
        val ca = parse(checkNotNull(caDer)); val caKey = checkNotNull(caKey())
        val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val names = listOfNotNull(prefs.getString("dns", null)?.let { tlv(0x82, it.toByteArray(Charsets.US_ASCII)) }) +
            hosts.map { tlv(0x87, ip4(it)) }
        val ext = tlv(0x30,
            ext("2.5.29.19", true, tlv(0x30)),
            ext("2.5.29.15", true, tlv(0x03, byteArrayOf(7, 0x80.toByte()))),
            ext("2.5.29.37", false, tlv(0x30, oid("1.3.6.1.5.5.7.3.1"))),
            ext("2.5.29.17", false, tlv(0x30, *names.toTypedArray())),
            ext("2.5.29.14", false, tlv(0x04, keyId(pair.public.encoded))),
            ext("2.5.29.35", false, tlv(0x30, tlv(0x80, keyId(ca.publicKey.encoded)))))
        val now = System.currentTimeMillis()
        val der = build(ca.subjectX500Principal.encoded, dn("Smart Aura IME server"), now - DAY,
            minOf(now + 90 * DAY, ca.notAfter.time), pair.public.encoded, ext, caKey)
        val alias = "leaf${serial++}"
        leaves[alias] = Leaf(pair.private, arrayOf(parse(der), ca), hosts, now)
        leaves.remove("leaf${serial - 4}") // 握手の途中かもしれないので、少しだけ前のものも残す
        current = alias
        Log.i(TAG, "server certificate issued for ${hosts.size} addresses")
        return alias
    }

    private val keyManager = object : X509ExtendedKeyManager() {
        private fun pick(type: String?, local: InetAddress?): String? =
            if (type != "EC") null else try { ensureLeaf(local?.hostAddress) } catch (e: Exception) { Log.w(TAG, "issue failed", e); current }
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = pick(type, socket?.localAddress)
        override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = pick(type, null)
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = pick(type, null)?.let { arrayOf(it) }
        override fun getCertificateChain(alias: String?) = alias?.let { leaves[it]?.chain }
        override fun getPrivateKey(alias: String?) = alias?.let { leaves[it]?.key }
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    // ---- 証明書(X.509)を DER で組み立てる ----
    private fun build(issuer: ByteArray, subject: ByteArray, from: Long, to: Long, spki: ByteArray, ext: ByteArray, signer: PrivateKey): ByteArray {
        val alg = tlv(0x30, oid("1.2.840.10045.4.3.2")) // ecdsa-with-SHA256
        val number = BigInteger(1, ByteArray(16).also { random.nextBytes(it); it[0] = (it[0].toInt() and 0x7f or 0x40).toByte() })
        val tbs = tlv(0x30, tlv(0xA0, tlv(0x02, byteArrayOf(2))), tlv(0x02, number.toByteArray()), alg, issuer,
            tlv(0x30, time(from), time(to)), subject, spki, tlv(0xA3, ext))
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(signer); update(tbs); sign() }
        return tlv(0x30, tbs, alg, tlv(0x03, byteArrayOf(0) + sig)).also { parse(it) }
    }

    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(); val n = parts.sumOf { it.size }
        out.write(tag)
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            else -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
        }
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun oid(s: String): ByteArray {
        val p = s.split('.').map { it.toInt() }; val out = ByteArrayOutputStream()
        out.write(p[0] * 40 + p[1])
        for (v in p.drop(2)) {
            var shift = 28
            while (shift > 0 && v shr shift == 0) shift -= 7
            while (shift > 0) { out.write((v shr shift and 0x7f) or 0x80); shift -= 7 }
            out.write(v and 0x7f)
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun ext(id: String, critical: Boolean, value: ByteArray) =
        if (critical) tlv(0x30, oid(id), tlv(0x01, byteArrayOf(-1)), tlv(0x04, value)) else tlv(0x30, oid(id), tlv(0x04, value))

    private fun dn(cn: String) = tlv(0x30, tlv(0x31, tlv(0x30, oid("2.5.4.3"), tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))

    private fun time(ms: Long) = tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms)).toByteArray(Charsets.US_ASCII))

    private fun keyId(spki: ByteArray) = MessageDigest.getInstance("SHA-1").digest(spki.copyOfRange(spki.size - 65, spki.size)) // P-256 の公開鍵は最後の65バイト

    private fun ip4(s: String) = s.split('.').map { it.toInt().toByte() }.toByteArray()

    private fun allowedIp(s: String): Boolean {
        if (!s.matches(Regex("""\d+\.\d+\.\d+\.\d+"""))) return false
        val a = ip4(s)
        return RANGES.any { (ip, mask) -> val i = ip4(ip); val m = ip4(mask); (0..3).all { (a[it].toInt() and m[it].toInt()) == i[it].toInt() } }
    }

    private fun parse(der: ByteArray) =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    companion object {
        private const val TAG = "Tls"
        private const val ALIAS = "smartaura-ca"
        private const val DAY = 86_400_000L
        private val RANGES = listOf("10.0.0.0" to "255.0.0.0", "172.16.0.0" to "255.240.0.0",
            "192.168.0.0" to "255.255.0.0", "100.64.0.0" to "255.192.0.0")
        @Volatile private var instance: Tls? = null
        fun get(c: Context): Tls = instance ?: synchronized(this) { instance ?: Tls(c.applicationContext).also { instance = it } }
    }
}
