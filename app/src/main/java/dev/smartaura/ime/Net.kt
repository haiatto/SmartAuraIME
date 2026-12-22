package dev.smartaura.ime

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

object Net {
    data class Endpoint(val label: String, val url: String)

    /** Wi-Fi(テザリング含む)のIPv4。wlan* を優先。 */
    fun lanIpv4(): String? {
        val c = ipv4s().filter { (_, a) -> a.isSiteLocalAddress }
        return (c.firstOrNull { it.first.startsWith("wlan") } ?: c.firstOrNull())?.second?.hostAddress
    }

    /** Tailscale のIP（100.64.0.0/10 の範囲） */
    fun tailscaleIpv4(): String? = ipv4s().map { it.second }.firstOrNull { isCgnat(it) }?.hostAddress

    /** Tailscale の名前（MagicDNS）。逆引きは別スレッドで行い、ここではキャッシュを返す。 */
    @Volatile var tailscaleName: String? = null
        private set
    @Volatile private var lookedUpFor: String? = null
    private val looking = AtomicBoolean(false)

    /** 表示用の接続先一覧。名前が引けたら onUpdate が呼ばれる（別スレッドから）。 */
    fun endpoints(port: Int, onUpdate: () -> Unit): List<Endpoint> {
        val list = mutableListOf<Endpoint>()
        lanIpv4()?.let { list += Endpoint("Wi-Fi", "http://$it:$port") }
        val ts = tailscaleIpv4()
        if (ts != null) {
            if (lookedUpFor != ts && looking.compareAndSet(false, true)) {
                Thread {
                    tailscaleName = try { ptrLookup(ts, "100.100.100.100") } catch (e: Exception) { null }
                    lookedUpFor = ts
                    looking.set(false)
                    onUpdate()
                }.start()
            }
            tailscaleName?.let {
                // MagicDNS が効いている端末なら、先頭の名前だけでも開ける
                list += Endpoint("Tailscale名", "http://${it.substringBefore('.')}:$port")
                list += Endpoint("Tailscale名(長)", "http://$it:$port")
            }
            list += Endpoint("Tailscale", "http://$ts:$port")
        }
        return list
    }

    /** この Aura の IPv4 すべて（証明書に書く住所） */
    fun serverIps(): List<String> = ipv4s().mapNotNull { it.second.hostAddress }

    /** Tailscale の名前をその場で引く（通信するので別スレッドから） */
    fun tailscaleNameNow(): String? = tailscaleName ?: tailscaleIpv4()?.let { ip ->
        try { ptrLookup(ip, "100.100.100.100") } catch (e: Exception) { null }
    }

    private fun ipv4s(): List<Pair<String, Inet4Address>> =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { nif.name to it } }

    private fun isCgnat(a: Inet4Address): Boolean {
        val b = a.address
        return (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
    }

    /** 最小のDNS逆引き（PTR）。Tailscale の 100.100.100.100 に直接聞く。 */
    private fun ptrLookup(ip: String, server: String): String? {
        val qname = ip.split('.').reversed().joinToString(".") + ".in-addr.arpa"
        val q = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0))
            qname.split('.').forEach { write(it.length); write(it.toByteArray()) }
            write(byteArrayOf(0, 0, 12, 0, 1)) // QTYPE=PTR, QCLASS=IN
        }.toByteArray()
        DatagramSocket().use { s ->
            s.soTimeout = 2000
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(server), 53))
            val buf = ByteArray(512)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            val an = ((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff)
            if (an == 0) return null
            var i = q.size // 質問部の後ろから回答
            i = skipName(buf, i)
            i += 10 // TYPE CLASS TTL RDLENGTH
            return readName(buf, i).trimEnd('.').ifEmpty { null }
        }
    }

    private fun skipName(b: ByteArray, start: Int): Int {
        var i = start
        while (true) {
            val len = b[i].toInt() and 0xff
            if (len == 0) return i + 1
            if (len and 0xc0 == 0xc0) return i + 2
            i += len + 1
        }
    }

    private fun readName(b: ByteArray, start: Int): String {
        val sb = StringBuilder()
        var i = start
        var guard = 0
        while (guard++ < 64) {
            val len = b[i].toInt() and 0xff
            if (len == 0) break
            if (len and 0xc0 == 0xc0) { i = ((len and 0x3f) shl 8) or (b[i + 1].toInt() and 0xff); continue }
            sb.append(String(b, i + 1, len, Charsets.US_ASCII)).append('.')
            i += len + 1
        }
        return sb.toString()
    }

}
